package org.zephy.znbt

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.nbt.TagParser
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import org.zephy.zcore.ItemUtils
import org.zephy.zcore.TextUtils
import org.zephy.zcore.ZCore
import java.io.ByteArrayInputStream
import java.util.WeakHashMap
import kotlin.random.Random

object ZNBT : ClientModInitializer {
    private const val NBT_ACTIONS_KEY = "nbtActions"
    private const val DEFAULT_COMPONENT = "custom_data"

    @JvmStatic
    var isDebug = false

    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
    private val lock = Any()

    private val NBT_TYPES = setOf(
        "byte",
        "short",
        "int",
        "long",
        "float",
        "double",
        "string",
        "byteArray",
        "intArray",
        "longArray",
        "boolean",
        "compoundTag",
        "snbt",
    )

    private class ComponentTarget(
        val read: (ItemStack) -> CompoundTag?,
        val write: (ItemStack, CompoundTag) -> Unit,
    )

    private val componentTargets = mapOf(
        DEFAULT_COMPONENT to ComponentTarget(ItemUtils::getCustomData, ItemUtils::setCustomData),
    )

    private class NbtAction(
        val moduleName: String,
        val action: String,
        val component: String,
        val path: String,
        val type: String?,
        val value: String?,
        val priority: Int,
        val session: Int = ZNBT.session,
    ) {
        val key get() = "$moduleName:$component:$path"
        val parsedValue: JsonElement by lazy { value?.let { JsonParser.parseString(it) } ?: JsonNull.INSTANCE }
        val json: String by lazy { toJson() }

        fun toJson(): String = gson.toJson(JsonObject().apply {
            addProperty("moduleName", moduleName)
            addProperty("action", action)
            addProperty("component", component)
            addProperty("path", path)
            addProperty("type", type)
            addProperty("value", value)
            addProperty("priority", priority)
            addProperty("session", session)
        })

        companion object {
            fun fromJson(json: String): NbtAction? = runCatching {
                val obj = JsonParser.parseString(json).asJsonObject
                fun str(name: String) = obj.get(name)?.takeUnless { it.isJsonNull }?.asString
                NbtAction(
                    moduleName = str("moduleName") ?: return null,
                    action = str("action") ?: return null,
                    component = str("component") ?: DEFAULT_COMPONENT,
                    path = str("path") ?: return null,
                    type = str("type"),
                    value = str("value"),
                    priority = obj.get("priority")?.takeUnless { it.isJsonNull }?.asDouble?.toInt() ?: 0,
                    session = obj.get("session")?.takeUnless { it.isJsonNull }?.asInt ?: return null,
                )
            }.getOrNull()
        }
    }

    private class Stamp(val version: Int, val customData: CustomData?, val ok: Boolean)
    private class Merged(val version: Int, val actions: List<NbtAction>)

    // skyblockUUID -> moduleName -> actionKey -> action
    private val registeredNbtChanges = HashMap<String, HashMap<String, LinkedHashMap<String, NbtAction>>>()

    private var actionsVersion = 0
    private var session = Random.nextInt()
    private val appliedStamps = WeakHashMap<ItemStack, Stamp>()
    private val mergedCache = HashMap<String, Merged>()

    override fun onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register { replayAllSlots() }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> unload() }
    }

    @JvmStatic
    @JvmOverloads
    fun set(
        item: Any?,
        moduleName: String,
        path: String,
        value: Any?,
        type: String?,
        component: String? = DEFAULT_COMPONENT,
        priority: Int = 0,
    ): Boolean {
        requireNotNull(value) { "ZNBT.set: value is undefined" }
        requireNotNull(type) { "ZNBT.set: type is undefined" }
        requireNotNull(component) { "ZNBT.set: component is undefined" }
        val json = if (value is Tag) JsonPrimitive(value.toString()) else toJson(value)
        return applyNbtChange(item, NbtAction(moduleName, "set", component, path, type, gson.toJson(json), priority))
    }

    @JvmStatic
    @JvmOverloads
    fun remove(
        item: Any?,
        moduleName: String,
        path: String,
        component: String? = DEFAULT_COMPONENT,
        priority: Int = 0,
    ): Boolean {
        requireNotNull(component) { "ZNBT.remove: component is undefined" }
        return applyNbtChange(item, NbtAction(moduleName, "remove", component, path, null, null, priority))
    }

    @JvmStatic
    fun replay(item: Any?): Boolean {
        val itemStack = ItemUtils.getItemStack(item) ?: return false
        return synchronized(lock) { replayNbtActions(itemStack) }
    }

    @JvmStatic
    fun clearAll() = synchronized(lock) {
        registeredNbtChanges.clear()
        bump()
    }

    @JvmStatic
    fun clearModule(moduleName: String) = synchronized(lock) {
        registeredNbtChanges.values.forEach { it.remove(moduleName) }
        registeredNbtChanges.values.removeIf { it.isEmpty() }
        bump()
    }

    @JvmStatic
    @JvmOverloads
    fun clearItem(item: Any?, itemUUID: String? = null): Boolean = synchronized(lock) {
        val itemStack = ItemUtils.getItemStack(item)
        if (itemStack != null) {
            val target = componentTargets.getValue(DEFAULT_COMPONENT)
            val nbt = target.read(itemStack)
            if (nbt != null && nbt.contains(NBT_ACTIONS_KEY)) {
                nbt.remove(NBT_ACTIONS_KEY)
                target.write(itemStack, nbt)
            }
        }

        val uuid = itemUUID ?: itemStack?.let(ItemUtils::getSkyblockItemUUID)
        if (uuid != null) registeredNbtChanges.remove(uuid)
        bump()
        true
    }

    @JvmStatic
    fun unload() = synchronized(lock) {
        registeredNbtChanges.clear()
        session = Random.nextInt()
        bump()
    }

    @JvmStatic
    fun getCustomDataComponent(itemStack: ItemStack): CustomData? = itemStack.get(DataComponents.CUSTOM_DATA)

    @JvmStatic
    fun createCompound(): CompoundTag = CompoundTag()

    @JvmStatic
    fun createList(): ListTag = ListTag()

    @JvmStatic
    fun readCompressed(bytes: ByteArray): CompoundTag {
        return NbtIo.readCompressed(ByteArrayInputStream(bytes), NbtAccounter.unlimitedHeap())
    }

    @JvmStatic
    fun createItem(options: Map<*, *>): CompoundTag {
        val components = CompoundTag()
        option(options, "name")?.let { components.put("minecraft:custom_name", textTag(it)) }
        (option(options, "lore") as? List<*>)?.let { lines ->
            val lore = ListTag()
            lines.forEach { lore.add(textTag(it)) }
            components.put("minecraft:lore", lore)
        }
        (option(options, "color") as? Number)?.let { components.putInt("minecraft:dyed_color", it.toInt()) }
        option(options, "tooltipStyle")?.let { components.putString("minecraft:tooltip_style", it.toString()) }
        if (option(options, "glint") == true) {
            components.putBoolean("minecraft:enchantment_glint_override", true)
        }
        option(options, "skullTexture")?.let { texture ->
            val property = CompoundTag()
            property.putString("name", "textures")
            property.putString("value", texture.toString())
            val properties = ListTag()
            properties.add(property)
            val profile = CompoundTag()
            profile.put("properties", properties)
            components.put("minecraft:profile", profile)
        }
        option(options, "customData")?.let { components.put("minecraft:custom_data", tagOf(it)) }

        val item = CompoundTag()
        item.putString("id", option(options, "id")?.toString() ?: "minecraft:air")
        item.putInt("count", (option(options, "count") as? Number)?.toInt() ?: 1)
        item.put("components", components)
        return item
    }

    @JvmStatic
    fun getSize(nbt: Tag): Int = when (nbt) {
        is CompoundTag -> nbt.size()
        is ListTag -> nbt.size
        else -> throw IllegalArgumentException("Tag has no size: ${nbt.javaClass.simpleName}")
    }

    @JvmStatic
    fun getKeys(nbt: Tag): Set<String> = compoundOf(nbt).keySet()

    @JvmStatic
    fun getEntries(nbt: Tag): Set<Map.Entry<String, Tag>> = compoundOf(nbt).entrySet()

    @JvmStatic
    fun hasKey(nbt: Tag, key: String): Boolean = compoundOf(nbt).contains(key)

    @JvmStatic
    fun removeKey(nbt: Tag, key: String): Tag? = compoundOf(nbt).remove(key)

    @JvmStatic
    fun getTag(nbt: Tag, key: String): Tag? = compoundOf(nbt).get(key)

    @JvmStatic
    fun setTag(nbt: Tag, key: String, value: Tag): Tag? = compoundOf(nbt).put(key, value)

    @JvmStatic
    fun getList(nbt: Tag, key: String): ListTag? = compoundOf(nbt).getList(key).orElse(null)

    @JvmStatic
    fun getStringAt(nbt: Tag, index: Int): String? = tagListOf(nbt).getString(index).orElse(null)

    @JvmStatic
    fun getCompoundAt(nbt: Tag, index: Int): CompoundTag? = tagListOf(nbt).getCompound(index).orElse(null)

    @JvmStatic
    fun addToList(nbt: Tag, value: Tag): Boolean = tagListOf(nbt).add(value)

    @JvmStatic
    fun getByte(nbt: Tag, key: String): Byte? = compoundOf(nbt).getByte(key).orElse(null)

    @JvmStatic
    fun getShort(nbt: Tag, key: String): Short? = compoundOf(nbt).getShort(key).orElse(null)

    @JvmStatic
    fun getInteger(nbt: Tag, key: String): Int? = compoundOf(nbt).getInt(key).orElse(null)

    @JvmStatic
    fun getLong(nbt: Tag, key: String): Long? = compoundOf(nbt).getLong(key).orElse(null)

    @JvmStatic
    fun getFloat(nbt: Tag, key: String): Float? = compoundOf(nbt).getFloat(key).orElse(null)

    @JvmStatic
    fun getDouble(nbt: Tag, key: String): Double? = compoundOf(nbt).getDouble(key).orElse(null)

    @JvmStatic
    fun getString(nbt: Tag, key: String): String? = compoundOf(nbt).getString(key).orElse(null)

    @JvmStatic
    fun getByteArray(nbt: Tag, key: String): ByteArray? = compoundOf(nbt).getByteArray(key).orElse(null)

    @JvmStatic
    fun getIntArray(nbt: Tag, key: String): IntArray? = compoundOf(nbt).getIntArray(key).orElse(null)

    @JvmStatic
    fun getLongArray(nbt: Tag, key: String): LongArray? = compoundOf(nbt).getLongArray(key).orElse(null)

    @JvmStatic
    fun getBoolean(nbt: Tag, key: String): Boolean? = compoundOf(nbt).getBoolean(key).orElse(null)

    @JvmStatic
    fun setByte(nbt: Tag, key: String, value: Byte) = compoundOf(nbt).putByte(key, value)

    @JvmStatic
    fun setShort(nbt: Tag, key: String, value: Short) = compoundOf(nbt).putShort(key, value)

    @JvmStatic
    fun setInteger(nbt: Tag, key: String, value: Int) = compoundOf(nbt).putInt(key, value)

    @JvmStatic
    fun setLong(nbt: Tag, key: String, value: Long) = compoundOf(nbt).putLong(key, value)

    @JvmStatic
    fun setFloat(nbt: Tag, key: String, value: Float) = compoundOf(nbt).putFloat(key, value)

    @JvmStatic
    fun setDouble(nbt: Tag, key: String, value: Double) = compoundOf(nbt).putDouble(key, value)

    @JvmStatic
    fun setString(nbt: Tag, key: String, value: String) = compoundOf(nbt).putString(key, value)

    @JvmStatic
    fun setByteArray(nbt: Tag, key: String, value: ByteArray) = compoundOf(nbt).putByteArray(key, value)

    @JvmStatic
    fun setIntArray(nbt: Tag, key: String, value: IntArray) = compoundOf(nbt).putIntArray(key, value)

    @JvmStatic
    fun setLongArray(nbt: Tag, key: String, value: LongArray) = compoundOf(nbt).putLongArray(key, value)

    @JvmStatic
    fun setBoolean(nbt: Tag, key: String, value: Boolean) = compoundOf(nbt).putBoolean(key, value)

    private fun option(options: Map<*, *>, key: String): Any? = options[key]?.takeUnless(::isUndefined)

    private fun textTag(value: Any?): CompoundTag = CompoundTag().apply {
        putString("text", TextUtils.toFormattedString(value))
        putBoolean("italic", false)
    }

    private fun tagOf(value: Any): Tag {
        if (value is Tag) return value
        val wrapped = runCatching { value.javaClass.getMethod("toMC").invoke(value) as? Tag }.getOrNull()
        return wrapped ?: requireNotNull(ItemUtils.objectToNBTTag(value)) { "customData is not NBT: ${value.javaClass.simpleName}" }
    }

    private fun compoundOf(nbt: Tag): CompoundTag = nbt as CompoundTag

    private fun tagListOf(nbt: Tag): ListTag = nbt as ListTag

    @JvmStatic
    fun onTooltip(itemStack: ItemStack) {
        if (!ZCore.isRenderThread()) return
        try {
            synchronized(lock) { replayNbtActions(itemStack) }
        } catch (e: Exception) {
            ZCore.debug(isDebug, "ZNBT:Tooltip", "Replay failed", e)
        }
    }

    private fun replayAllSlots() {
        val player = ZCore.getMinecraft().player ?: return
        try {
            synchronized(lock) {
                for (slot in player.containerMenu.slots) {
                    val itemStack = slot.item
                    if (itemStack.isEmpty) continue
                    replayNbtActions(itemStack)
                }
            }
        } catch (e: Exception) {
            ZCore.debug(isDebug, "ZNBT:Tick", "Replay failed", e)
        }
    }

    private fun bump() {
        actionsVersion++
        appliedStamps.clear()
        mergedCache.clear()
    }

    private fun applyNbtChange(item: Any?, action: NbtAction): Boolean {
        val itemStack = ItemUtils.getItemStack(item) ?: throw IllegalArgumentException("Invalid item")

        require(action.path.split(".")[0] != NBT_ACTIONS_KEY) { "The $NBT_ACTIONS_KEY key is reserved" }
        require(action.component in componentTargets) { "Unknown NBT component: ${action.component}" }
        if (action.action == "set") {
            require(action.type in NBT_TYPES) { "Unknown or missing NBT type: ${action.type}" }
        }

        return synchronized(lock) {
            if (!registerNbtAction(itemStack, action)) return@synchronized replayNbtActions(itemStack)
            val ok = applyNbtActions(itemStack, listOf(action))
            appliedStamps.remove(itemStack)
            ok
        }
    }

    private fun registerNbtAction(itemStack: ItemStack, action: NbtAction): Boolean {
        var changed = false
        if (ZCore.isOnHypixel()) {
            ItemUtils.getSkyblockItemUUID(itemStack)?.let { changed = cacheNbtAction(it, action.key, action) }
        }
        if (persistNbtAction(itemStack, action)) changed = true
        if (changed) actionsVersion++
        return changed
    }

    private fun cacheNbtAction(skyblockUUID: String, key: String, action: NbtAction): Boolean {
        val moduleActions = registeredNbtChanges
            .getOrPut(skyblockUUID) { HashMap() }
            .getOrPut(action.moduleName) { LinkedHashMap() }
        if (moduleActions[key]?.json == action.json) return false
        moduleActions[key] = action
        mergedCache.remove(skyblockUUID)
        return true
    }

    private fun persistNbtAction(itemStack: ItemStack, action: NbtAction): Boolean {
        val target = componentTargets.getValue(DEFAULT_COMPONENT)
        val root = target.read(itemStack) ?: return false
        val store = getChildCompound(root, NBT_ACTIONS_KEY, true)!!

        if (store.getString(action.key).orElse(null) == action.json) return false
        store.putString(action.key, action.json)
        target.write(itemStack, root)
        return true
    }

    private fun loadNbtActions(itemStack: ItemStack): LinkedHashMap<String, NbtAction> {
        val actions = LinkedHashMap<String, NbtAction>()
        val root = componentTargets.getValue(DEFAULT_COMPONENT).read(itemStack) ?: return actions
        val store = getChildCompound(root, NBT_ACTIONS_KEY, false) ?: return actions
        for (key in store.keySet()) {
            val json = store.getString(key).orElse(null) ?: continue
            NbtAction.fromJson(json)?.takeIf { it.session == session }?.let { actions[key] = it }
        }
        return actions
    }

    private fun sortActions(actions: Collection<NbtAction>): List<NbtAction> =
        actions.sortedWith(compareBy<NbtAction> { it.priority }.thenBy { it.moduleName })

    private fun resolveActions(itemStack: ItemStack): List<NbtAction> {
        if (ZCore.isOnHypixel()) {
            val skyblockUUID = ItemUtils.getSkyblockItemUUID(itemStack)
            if (skyblockUUID != null) {
                mergedCache[skyblockUUID]?.takeIf { it.version == actionsVersion }?.let { return it.actions }

                val registered = registeredNbtChanges[skyblockUUID]
                val actions = if (registered != null) {
                    LinkedHashMap<String, NbtAction>().apply { registered.values.forEach(::putAll) }
                } else {
                    loadNbtActions(itemStack).also { loaded ->
                        loaded.forEach { (key, action) -> cacheNbtAction(skyblockUUID, key, action) }
                    }
                }
                val merged = Merged(actionsVersion, sortActions(actions.values))
                mergedCache[skyblockUUID] = merged
                return merged.actions
            }
        }
        return sortActions(loadNbtActions(itemStack).values)
    }

    private fun replayNbtActions(itemStack: ItemStack): Boolean {
        val stamp = appliedStamps[itemStack]
        val cdBefore = itemStack.get(DataComponents.CUSTOM_DATA)
        if (stamp != null && stamp.version == actionsVersion && stamp.customData === cdBefore) return stamp.ok

        val actions = resolveActions(itemStack)
        val ok = actions.isEmpty() || applyNbtActions(itemStack, actions)

        appliedStamps[itemStack] = Stamp(actionsVersion, itemStack.get(DataComponents.CUSTOM_DATA), ok)
        return ok
    }

    private fun applyNbtActions(itemStack: ItemStack, actions: List<NbtAction>): Boolean {
        var ok = true
        for ([componentName, componentActions] in actions.groupBy { it.component }) {
            val target = componentTargets[componentName]
            if (target == null) {
                ok = false
                ZCore.debug(isDebug, "ZNBT:NBT", "Unknown component: $componentName")
                continue
            }

            try {
                val tag = target.read(itemStack) ?: continue
                var changed = false
                for (action in componentActions) {
                    if (applyNbtAction(tag, action)) changed = true
                }
                if (changed) target.write(itemStack, tag)
            } catch (e: Exception) {
                ok = false
                ZCore.debug(isDebug, "ZNBT:NBT:$componentName", "Error", e)
            }
        }
        return ok
    }

    private fun getChildCompound(parent: CompoundTag, key: String, create: Boolean): CompoundTag? {
        parent.getCompound(key).orElse(null)?.let { return it }
        if (!create) return null
        return CompoundTag().also { parent.put(key, it) }
    }

    private fun applyNbtAction(root: CompoundTag, action: NbtAction): Boolean {
        val parts = action.path.split(".").filter { it.isNotEmpty() }.toMutableList()
        require(parts.isNotEmpty()) { "NBT path is empty" }

        val last = parts.removeAt(parts.lastIndex)
        val isSet = action.action == "set"
        var changed = false
        var current = root
        for (part in parts) {
            val existed = current.contains(part)
            current = getChildCompound(current, part, isSet) ?: return false
            if (!existed) changed = true
        }

        if (!isSet) {
            if (!current.contains(last)) return changed
            current.remove(last)
            return true
        }
        return putNbtValue(current, last, action.parsedValue, action.type!!) || changed
    }

    private fun putNbtValue(compound: CompoundTag, key: String, value: JsonElement, type: String): Boolean {
        val prev = compound.get(key)?.copy()
        when (type) {
            "snbt", "compoundTag" -> compound.put(key, TagParser.create(NbtOps.INSTANCE).parseFully(jsString(value)))
            "string" -> compound.putString(key, jsString(value))
            "boolean" -> compound.putBoolean(key, jsTruthy(value))
            "byte" -> compound.putByte(key, jsNumber(value).toInt().toByte())
            "short" -> compound.putShort(key, jsNumber(value).toInt().toShort())
            "int" -> compound.putInt(key, jsNumber(value).toInt())
            "long" -> compound.putLong(key, jsLong(value))
            "float" -> compound.putFloat(key, jsNumber(value).toFloat())
            "double" -> compound.putDouble(key, jsNumber(value))
            "byteArray" -> compound.putByteArray(key, jsArray(value).map { jsNumber(it).toInt().toByte() }.toByteArray())
            "intArray" -> compound.putIntArray(key, jsArray(value).map { jsNumber(it).toInt() }.toIntArray())
            "longArray" -> compound.putLongArray(key, jsArray(value).map(::jsLong).toLongArray())
            else -> throw IllegalArgumentException("Unknown NBT type: $type")
        }
        return prev == null || prev != compound.get(key)
    }

    private fun jsArray(value: JsonElement): List<JsonElement> =
        if (value.isJsonArray) value.asJsonArray.toList() else listOf(value)

    private fun jsString(value: JsonElement): String = when {
        value.isJsonNull -> "null"
        value.isJsonArray -> value.asJsonArray.joinToString(",") { if (it.isJsonNull) "" else jsString(it) }
        value.isJsonObject -> value.toString()
        value.asJsonPrimitive.isNumber -> formatNumber(value.asDouble)
        else -> value.asString
    }

    private fun jsNumber(value: JsonElement): Double = when {
        value.isJsonNull -> 0.0
        value.isJsonPrimitive -> {
            val primitive = value.asJsonPrimitive
            when {
                primitive.isNumber -> primitive.asDouble
                primitive.isBoolean -> if (primitive.asBoolean) 1.0 else 0.0
                else -> primitive.asString.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
            }
        }
        else -> Double.NaN
    }

    private fun jsLong(value: JsonElement): Long {
        if (value.isJsonPrimitive && value.asJsonPrimitive.isString) return value.asString.trim().toLong()
        if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) return value.asJsonPrimitive.asNumber.let {
            if (it.toString().contains('.')) it.toDouble().toLong() else it.toLong()
        }
        return jsNumber(value).toLong()
    }

    private fun jsTruthy(value: JsonElement): Boolean = when {
        value.isJsonNull -> false
        value.isJsonPrimitive -> {
            val primitive = value.asJsonPrimitive
            when {
                primitive.isBoolean -> primitive.asBoolean
                primitive.isNumber -> primitive.asDouble.let { it != 0.0 && !it.isNaN() }
                else -> primitive.asString.isNotEmpty()
            }
        }
        else -> true
    }

    private fun formatNumber(d: Double): String =
        if (d % 1.0 == 0.0 && !d.isInfinite() && kotlin.math.abs(d) < 1e21) d.toLong().toString() else d.toString()

    private fun isUndefined(value: Any?): Boolean = value?.javaClass?.name == "org.mozilla.javascript.Undefined"

    private fun toJson(value: Any?): JsonElement = when {
        value == null || isUndefined(value) -> JsonNull.INSTANCE
        else -> toJsonValue(value)
    }

    private fun toJsonValue(value: Any): JsonElement = when (value) {
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Double -> if (value % 1.0 == 0.0 && !value.isInfinite() && kotlin.math.abs(value) < 9.007199254740992E15) {
            JsonPrimitive(value.toLong())
        } else {
            JsonPrimitive(value)
        }
        is Float -> toJson(value.toDouble())
        is Number -> JsonPrimitive(value)
        is CharSequence -> JsonPrimitive(value.toString())
        is Char -> JsonPrimitive(value.toString())
        is ByteArray -> JsonArray().apply { value.forEach { add(it) } }
        is IntArray -> JsonArray().apply { value.forEach { add(it) } }
        is LongArray -> JsonArray().apply { value.forEach { add(it) } }
        is Array<*> -> JsonArray().apply { value.forEach { add(toJson(it)) } }
        is List<*> -> JsonArray().apply { value.forEach { add(toJson(it)) } }
        is Map<*, *> -> JsonObject().apply { value.forEach { (k, v) -> if (!isUndefined(v)) add(k.toString(), toJson(v)) } }
        is Iterable<*> -> JsonArray().apply { value.forEach { add(toJson(it)) } }
        else -> JsonPrimitive(value.toString())
    }
}
