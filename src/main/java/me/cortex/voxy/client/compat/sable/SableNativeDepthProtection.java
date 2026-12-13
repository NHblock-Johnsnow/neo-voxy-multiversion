package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;

public final class SableNativeDepthProtection {
    private static final double OVERHANG = 2.0;

    private SableNativeDepthProtection() {}

    public static void collect(NativeDepthProtection.Prepared pass, Viewport<?> viewport, float fadeStart) {
        var pose = pass.pose;
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        var container = SubLevelContainer.getContainer(level);
        if (container == null || container.getAllSubLevels().isEmpty()) return;
        for (var subLevel : container.getAllSubLevels()) {
            var bounds = subLevel.getPlot().getBoundingBox();
            if (bounds == null) continue;
            double cx = ((double) bounds.minX() + bounds.maxX() + 1) * 0.5;
            double cy = ((double) bounds.minY() + bounds.maxY() + 1) * 0.5;
            double cz = ((double) bounds.minZ() + bounds.maxZ() + 1) * 0.5;
            double hx = ((double) bounds.maxX() - bounds.minX() + 1) * 0.5 + OVERHANG;
            double hy = ((double) bounds.maxY() - bounds.minY() + 1) * 0.5 + OVERHANG;
            double hz = ((double) bounds.maxZ() - bounds.minZ() + 1) * 0.5 + OVERHANG;

            // 先用 double 消除相机和地块的大坐标，再上传以船体中心为原点的矩阵。
            subLevel.renderPose().bakeIntoMatrix(pose).translate(cx, cy, cz);
            pose.m30(pose.m30() - viewport.cameraX);
            pose.m31(pose.m31() - viewport.cameraY);
            pose.m32(pose.m32() - viewport.cameraZ);
            pass.add(viewport, fadeStart, hx, hy, hz);
        }
    }
}
