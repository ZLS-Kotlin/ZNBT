package org.zephy.znbt.mixins;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.zephy.znbt.ZNBT;

import java.util.List;

@Mixin(ItemStack.class)
public class ItemStackMixin {
    @Inject(
        method = "getTooltipLines",
        at = @At("HEAD")
    )
    private void znbt$replayBeforeTooltip(
        Item.TooltipContext context,
        @Nullable Player player,
        TooltipFlag flag,
        CallbackInfoReturnable<List<Component>> cir
    ) {
        ZNBT.onTooltip((ItemStack)(Object)this);
    }
}
