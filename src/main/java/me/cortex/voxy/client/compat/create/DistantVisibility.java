package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;

public final class DistantVisibility {
    private DistantVisibility() {}

    public static boolean isBoxVisible(Viewport<?> viewport,
                                       double minX, double minY, double minZ,
                                       double maxX, double maxY, double maxZ) {
        float x0 = (float) (minX - viewport.cameraX);
        float y0 = (float) (minY - viewport.cameraY);
        float z0 = (float) (minZ - viewport.cameraZ);
        float x1 = (float) (maxX - viewport.cameraX);
        float y1 = (float) (maxY - viewport.cameraY);
        float z1 = (float) (maxZ - viewport.cameraZ);
        return inFrustum(viewport, x0, y0, z0, x1, y1, z1);
    }

    static boolean testBox(Viewport<?> viewport, float x0, float y0, float z0, float x1, float y1, float z1) {
        if (!inFrustum(viewport, x0, y0, z0, x1, y1, z1)) return false;
        // 曲面投影不能由平面包围盒可靠估算像素尺寸。
        return VoxyConfig.CONFIG.earthCurveRatio >= 50
                || !DistantMeshLod.isSubpixel(viewport.MVP, x0, y0, z0, x1, y1, z1,
                viewport.width, viewport.height, viewport.lodSelection.visibilityPixels,
                viewport.lodSelection.fullDetailDistance);
    }

    private static boolean inFrustum(Viewport<?> viewport, float x0, float y0, float z0, float x1, float y1, float z1) {
        int curveRatio = VoxyConfig.CONFIG.earthCurveRatio;
        if (curveRatio < 50) return viewport.frustum.testAab(x0, y0, z0, x1, y1, z1);
        // 世界曲率会使远景向下弯曲并轻微向相机内收，按最远水平角点保守扩展底部包围盒避免误剔除。
        float maxX = Math.max(Math.abs(x0), Math.abs(x1));
        float maxZ = Math.max(Math.abs(z0), Math.abs(z1));
        float dist = (float) Math.hypot(maxX, maxZ);
        float startDist = Math.max(Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0f - 16.0f, 16.0f);
        float curvedDist = dist - startDist;
        if (curvedDist > 0.0f) {
            float localRadius = Math.max(6371000.0f / curveRatio + y0, 1.0f);
            float angle = curvedDist / localRadius;
            y0 += (float) ((Math.cos(angle) - 1.0) * localRadius);
        }
        return viewport.frustum.testAab(x0, y0, z0, x1, y1, z1);
    }
}
