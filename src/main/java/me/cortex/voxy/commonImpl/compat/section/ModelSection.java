package me.cortex.voxy.commonImpl.compat.section;

import me.cortex.voxy.api.SectionModelProvider.Material;
import me.cortex.voxy.api.SectionModelProvider.Model;

import net.minecraft.core.BlockPos;
import java.util.*;
import java.util.function.LongFunction;

/** One immutable entry per claimed block, not per voxel. X is the least significant nibble. */
public record ModelSection(int sx, int sy, int sz, List<Entry> entries, long[] holders, List<Material> materials, List<Material> coarseMaterials, Set<Long> dependencies) {
    public record Entry(int index, int light, Model model) {}

    private static long key(BlockPos pos) {
        return ModelStorage.key(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
    }

    private Model modelAt(BlockPos pos) {
        int index = (pos.getX() & 15) | ((pos.getZ() & 15) << 4) | ((pos.getY() & 15) << 8);
        int lo = 0, hi = entries.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            var entry = entries.get(mid);
            if (entry.index == index) return entry.model;
            if (entry.index < index) lo = mid + 1;
            else hi = mid - 1;
        }
        return null;
    }

    /** Resolve on the client thread. Workers never look into a changing section map. */
    public ModelSection resolved(LongFunction<ModelSection> lookup) {
        if (dependencies.isEmpty()) return this;
        ArrayList<Entry> copy = null;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            var pos = e.model.dependency();
            if (pos == null) continue;
            var section = lookup.apply(key(pos));
            var parent = section == null ? null : section.modelAt(pos);
            if (parent == null) continue;
            var resolved = e.model.resolve(parent);
            if (resolved == e.model) continue;
            if (copy == null) copy = new ArrayList<>(entries);
            copy.set(i, new Entry(e.index, e.light, resolved));
        }
        return copy == null ? this : of(sx, sy, sz, copy);
    }

    public static ModelSection of(int x, int y, int z, Collection<Entry> entries) {
        long[] mask = new long[64];
        var materials = new LinkedHashSet<Material>();
        var coarseMaterials = new LinkedHashSet<Material>();
        Set<Long> dependencies = null;
        boolean complete = true;
        var unique = new HashMap<Model, Model>();
        var ordered = new ArrayList<>(entries);
        ordered.sort(Comparator.comparingInt(Entry::index));
        for (int n = 0; n < ordered.size(); n++) {
            var entry = ordered.get(n);
            int i = entry.index;
            if (i < 0 || i >= 4096 || (mask[i >>> 6] & (1L << i)) != 0)
                throw new IllegalArgumentException("Invalid model index " + i);
            mask[i >>> 6] |= 1L << i;
            var shared = unique.putIfAbsent(entry.model, entry.model);
            if (shared == null) {
                BlockPos dependency = entry.model.dependency();
                if (dependency != null) {
                    if (dependencies == null) dependencies = new HashSet<>();
                    dependencies.add(key(dependency));
                }
                entry.model.materials(materials::add);
                var material = entry.model.coarseMaterial();
                if (material == null) complete = false;
                else coarseMaterials.add(material);
            } else if (shared != entry.model) ordered.set(n, new Entry(i, entry.light, shared));
        }
        return new ModelSection(x, y, z, List.copyOf(ordered), mask, List.copyOf(materials), complete ? List.copyOf(coarseMaterials) : List.of(),
                dependencies == null ? Set.of() : Set.copyOf(dependencies));
    }
}
