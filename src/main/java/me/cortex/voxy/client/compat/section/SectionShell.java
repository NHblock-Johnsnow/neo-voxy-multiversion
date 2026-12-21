package me.cortex.voxy.client.compat.section;

import me.cortex.voxy.api.SectionModelProvider.Material;
import me.cortex.voxy.api.SectionModelProvider.VertexSink;
import me.cortex.voxy.commonImpl.compat.section.ModelSection;
import net.minecraft.core.Direction;

/** Distant section shell. Do not generate the full mesh or run the triangle voxelizer. */
final class SectionShell {
    private static final Direction[] FACES = Direction.values();
    private static final int[][] CORNERS = {
            {4, 0, 1, 5}, {2, 6, 7, 3}, {1, 0, 2, 3},
            {4, 5, 7, 6}, {0, 4, 6, 2}, {5, 1, 3, 7}
    };
    private static final int[] STEP = {-256, 256, -16, 16, -1, 1};
    private static final int[] AXIS = {8, 8, 4, 4, 0, 0};

    // Use the existing mesh as hysteresis state. Never rebuild both tiers on each boundary crossing.
    static boolean coarse(double distanceSq, int limit, boolean wasCoarse) {
        if (limit <= 0) return false;
        double boundary = wasCoarse ? limit : limit + 32.0;
        return distanceSq > boundary * boundary;
    }

    // Reciprocal tan(vertical FOV / 2) scales with optical magnification, not with window size.
    // Use the same 1.5x threshold as DH so normal walking, sprinting and bow FOV changes are ignored.
    static double zoomRadiusSq(double projectionY, int configuredFov, int limit, double maxRange) {
        double zoom = Math.abs(projectionY) * Math.tan(Math.toRadians(configuredFov) * 0.5);
        if (!Double.isFinite(zoom) || zoom < 1.5 || limit <= 0 || maxRange <= limit) return 0;
        double radius = Math.min(maxRange, limit * zoom);
        return radius * radius;
    }

    record Palette(Material[] materials, long[] opaque) {
        boolean hides(int i, Material adjacent) {
            return (opaque[i >>> 6] & (1L << i)) != 0 || adjacent.equals(materials[i]);
        }
    }

    static Palette palette(ModelSection section, java.util.function.Predicate<Material> occludes) {
        var values = new Material[4096];
        long[] opaque = new long[64];
        for (var entry : section.entries()) {
            int i = entry.index();
            var material = values[i] = entry.model().coarseMaterial();
            if (occludes.test(material)) opaque[i >>> 6] |= 1L << i;
        }
        return new Palette(values, opaque);
    }

    static void emit(Palette palette, int i, VertexSink sink) {
        var material = palette.materials[i];
        if (material == null) return;
        for (int d = 0; d < 6; d++) {
            int axis = (i >> AXIS[d]) & 15;
            if (axis != ((d & 1) == 0 ? 0 : 15) && palette.hides(i + STEP[d], material)) continue;
            for (int c : CORNERS[d]) {
                float x = c & 1, y = (c >>> 1) & 1, z = c >>> 2;
                float u = switch (FACES[d]) {
                    case NORTH -> 1 - x;
                    case EAST -> 1 - z;
                    case WEST -> z;
                    default -> x;
                };
                float v = d == 0 ? 1 - z : d == 1 ? z : 1 - y;
                sink.vertex(material, FACES[d], x, y, z, u, v);
            }
        }
    }
}
