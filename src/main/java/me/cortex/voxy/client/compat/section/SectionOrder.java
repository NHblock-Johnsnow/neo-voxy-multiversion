package me.cortex.voxy.client.compat.section;

import it.unimi.dsi.fastutil.longs.LongComparator;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Immutable ordering for one camera position. Prefer nearby sections in front without starving the back. */
record SectionOrder(Vec3 center, Vec3 forward) implements LongComparator {
    double score(long key) {
        double x = BlockPos.getX(key) * 16.0 + 8 - center.x;
        double y = BlockPos.getY(key) * 16.0 + 8 - center.y;
        double z = BlockPos.getZ(key) * 16.0 + 8 - center.z;
        double distance = Math.sqrt(x * x + y * y + z * z);
        return distance - 0.45 * (x * forward.x + y * forward.y + z * forward.z);
    }

    @Override public int compare(long a, long b) {
        int order = Double.compare(score(a), score(b));
        return order != 0 ? order : Long.compare(a, b);
    }
}
