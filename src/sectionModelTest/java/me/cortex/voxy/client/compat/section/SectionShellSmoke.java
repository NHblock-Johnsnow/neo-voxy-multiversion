package me.cortex.voxy.client.compat.section;

import me.cortex.voxy.api.SectionModelProvider.Material;
import me.cortex.voxy.api.SectionModelProvider.VertexSink;
import me.cortex.voxy.commonImpl.compat.section.ModelStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

public final class SectionShellSmoke {
    public static void run() {
        var order = new SectionOrder(new Vec3(8, 8, 8), new Vec3(1, 0, 0));
        long front = ModelStorage.key(5, 0, 0), back = ModelStorage.key(-5, 0, 0);
        if (order.compare(front, back) >= 0 || order.compare(back, ModelStorage.key(20, 0, 0)) >= 0)
            throw new AssertionError("Camera priority");
        if (SectionShell.coarse(1000000, 0, false) || SectionShell.coarse(256*256, 256, true)
                || !SectionShell.coarse(270*270, 256, true) || SectionShell.coarse(270*270, 256, false)
                || !SectionShell.coarse(289*289, 256, false)) throw new AssertionError("Tier hysteresis");
        for (int fov : new int[]{45, 70, 100}) {
            double p = 1.0 / Math.tan(Math.toRadians(fov) * 0.5);
            if (SectionShell.zoomRadiusSq(p * 1.25, fov, 256, 4096) != 0
                    || SectionShell.zoomRadiusSq(p * 12, fov, 0, 4096) != 0
                    || SectionShell.zoomRadiusSq(p * 12, fov, 256, 2048) != 2048 * 2048
                    || Math.abs(SectionShell.zoomRadiusSq(p * 4, fov, 256, 4096) - 1024 * 1024) > 0.01
                    || SectionShell.zoomRadiusSq(Double.NaN, fov, 256, 4096) != 0)
                throw new AssertionError("Projection-based zoom radius");
        }
        var palette = new Material[4096];
        var shell = new SectionShell.Palette(palette, new long[64]);
        var material = new Material(Blocks.STONE.defaultBlockState(), 0x7f3366aa, false);
        int[] vertices = {0};
        VertexSink sink = (m, face, x, y, z, u, v) -> {
            if (m != material || u < 0 || u > 1 || v < 0 || v > 1) throw new AssertionError("Shell material or UV");
            vertices[0]++;
        };
        for (int step : new int[]{1, 16, 256}) {
            palette[0] = palette[step] = material;
            vertices[0] = 0;
            SectionShell.emit(shell, 0, sink);
            SectionShell.emit(shell, step, sink);
            if (vertices[0] != 40) throw new AssertionError("Internal shell face");
            palette[0] = palette[step] = null;
        }
        palette[0] = material;
        palette[1] = new Material(Blocks.STONE.defaultBlockState(), -1, false);
        vertices[0] = 0;
        SectionShell.emit(shell, 0, sink);
        if (vertices[0] != 24) throw new AssertionError("Cutout neighbor hides material");
        shell.opaque()[0] = 2;
        vertices[0] = 0;
        SectionShell.emit(shell, 0, sink);
        if (vertices[0] != 20) throw new AssertionError("Opaque neighbor did not cull internal face");
        shell.opaque()[0] = 0;
        palette[0] = palette[1] = null;
        palette[15] = palette[16] = palette[4095] = material;
        vertices[0] = 0;
        for (int i : new int[]{15, 16, 4095, 0}) SectionShell.emit(shell, i, sink);
        if (vertices[0] != 72) throw new AssertionError("Shell wrapped across section edge");
    }
}
