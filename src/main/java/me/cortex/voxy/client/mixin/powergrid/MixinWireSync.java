package me.cortex.voxy.client.mixin.powergrid;

import me.cortex.voxy.client.compat.powergrid.PowerGridWireRenderer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = {
        "org.patryk3211.powergrid.electricity.wire.BaseWireEntity",
        "org.patryk3211.powergrid.electricity.wire.HangingWireEntity",
        "org.patryk3211.powergrid.electricity.wire.powercord.CordEntity"
}, remap = false)
public abstract class MixinWireSync {
    @Inject(method = "onEntityDataPacket(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("RETURN"), require = 0)
    private void voxy$wireChanged(CallbackInfo ci) {
        PowerGridWireRenderer.onWireChanged((Entity) (Object) this);
    }
}
