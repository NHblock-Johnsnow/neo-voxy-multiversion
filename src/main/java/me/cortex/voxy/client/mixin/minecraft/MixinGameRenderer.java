package me.cortex.voxy.client.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = {GameRenderer.class}, priority = 1100)
public class MixinGameRenderer {
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxy$beginHandoffFrame(net.minecraft.client.DeltaTracker deltaTracker, CallbackInfo ci) {
        me.cortex.voxy.client.compat.SectionHandoff.beginFrame();
    }

    @WrapMethod(method = "getDepthFar()F")
    public float getDepthFar(Operation<Float> original) {
        if (VoxyConfig.CONFIG.isRenderingEnabled()
                && !me.cortex.voxy.client.core.util.RenderPassGuard.isSecondaryPass()
                && !me.cortex.voxy.client.core.VoxyRenderSystem.visionEffectPresent()) {
            float far = VoxyConfig.CONFIG.sectionRenderDistance * 32F * 4F;
            // 仅在存在 Sable 船体时按需扩展远裁剪面，避免污染原版 renderDistance 引发第三方倍率叠乘。
            if (VoxyConfig.CONFIG.sableLodRendering
                    && me.cortex.voxy.client.compat.ShipBorne.anyShipPresent()) {
                var mc = net.minecraft.client.Minecraft.getInstance();
                if (mc != null && mc.options != null) {
                    float sableFar = (float) me.cortex.voxy.client.compat.sable.SableClientRenderDistance
                            .getRenderDistanceBlocks(mc.options.getEffectiveRenderDistance()) + 256.0F;
                    far = Math.max(far, sableFar);
                }
            }
            return Math.max(original.call(), far);
        }
        return original.call();
    }
}
