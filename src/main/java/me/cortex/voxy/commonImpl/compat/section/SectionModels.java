package me.cortex.voxy.commonImpl.compat.section;

import me.cortex.voxy.api.SectionModelProvider;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.*;
import java.util.function.BooleanSupplier;

/** No client class references here: the ingest service is also used by dedicated servers. */
public final class SectionModels {
    private SectionModels() {}
    private static volatile Map<Block, ModelStorage> owners = Map.of();
    private static volatile List<ModelStorage> stores = List.of();
    private static final ThreadLocal<long[]> MASK = new ThreadLocal<>();
    private static BooleanSupplier onClientThread;

    public static synchronized ModelStorage register(ResourceLocation id, Set<Block> hosts,
                                                     SectionModelProvider provider, BooleanSupplier threadCheck) {
        if (hosts.isEmpty()) throw new IllegalArgumentException("No hosts for " + id);
        var store = new ModelStorage(id.toString(), hosts, provider);
        var next = new HashMap<>(owners);
        for (var block : hosts) if (next.putIfAbsent(block, store) != null)
            throw new IllegalArgumentException("Duplicate section model host: " + block);
        var all = new ArrayList<>(stores);
        if (all.stream().anyMatch(s -> s.table.equals(store.table)))
            throw new IllegalArgumentException("Duplicate section model provider: " + id);
        all.add(store);
        onClientThread = threadCheck;
        stores = List.copyOf(all);
        owners = Map.copyOf(next);
        return store;
    }

    private static long captureSequence; // game thread only
    public static final class Capture {
        private final long sequence = ++captureSequence;
        private final Map<ModelStorage, List<ModelSection.Entry>> values = new HashMap<>();
    }

    // Prefer the queued packet layers over the previous frame's visible light storage.
    record Lights(DataLayer sky, DataLayer block) {
        int at(LevelChunk chunk, net.minecraft.core.BlockPos pos) {
            int x = pos.getX() & 15, y = pos.getY() & 15, z = pos.getZ() & 15;
            int s = sky == null ? chunk.getLevel().getBrightness(LightLayer.SKY, pos) : sky.get(x, y, z);
            int b = block == null ? chunk.getLevel().getBrightness(LightLayer.BLOCK, pos) : block.get(x, y, z);
            return (s << 4) | b;
        }
    }

    /** A full chunk visits the BE map once. A single section never parses other sections. */
    public static Map<Integer, Capture> capture(LevelChunk chunk, Integer onlyY) {
        var registry = owners;
        if (registry.isEmpty() || chunk == null || !chunk.getLevel().isClientSide() || !onClientThread.getAsBoolean())
            return Map.of();
        if (onlyY != null) {
            int index = onlyY - chunk.getMinSection();
            if (index < 0 || index >= chunk.getSections().length
                    || !chunk.getSection(index).maybeHas(state -> registry.containsKey(state.getBlock()))) return Map.of();
        }
        var result = new HashMap<Integer, Capture>();
        var engine = chunk.getLevel().getLightEngine();
        var lights = new HashMap<Integer, Lights>();
        for (var be : chunk.getBlockEntities().values()) {
            var pos = be.getBlockPos();
            int sy = pos.getY() >> 4;
            if (onlyY != null && onlyY != sy || be.isRemoved()) continue;
            var store = registry.get(be.getBlockState().getBlock());
            if (store == null) continue;
            try {
                var model = store.provider.capture(be);
                if (model == null) continue;
                int index = (pos.getX() & 15) | ((pos.getZ() & 15) << 4) | ((pos.getY() & 15) << 8);
                int light = lights.computeIfAbsent(sy, y -> {
                    var p = SectionPos.of(chunk.getPos(), y);
                    return new Lights(engine.getLayerListener(LightLayer.SKY).getDataLayerData(p),
                            engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(p));
                }).at(chunk, pos);
                result.computeIfAbsent(sy, ignored -> new Capture()).values
                        .computeIfAbsent(store, ignored -> new ArrayList<>()).add(new ModelSection.Entry(index, light, model));
            } catch (RuntimeException | LinkageError e) {
                Logger.error("Capturing section model " + store.table + " at " + pos, e);
            }
        }
        return result;
    }

    public static void beginSection(SectionStorage storage, Capture capture, LevelChunkSection section, int x, int y, int z) {
        long[] mask = null;
        for (var store : stores) {
            try {
                var entries = capture == null ? null : capture.values.get(store);
                var snapshot = store.update(storage, ModelStorage.key(x, y, z), capture == null ? 0 : capture.sequence,
                        old -> resolve(store, old, entries, section, x, y, z));
                if (snapshot == null || snapshot.entries().isEmpty()) continue;
                if (mask == null) mask = snapshot.holders().clone();
                else for (int i = 0; i < mask.length; i++) mask[i] |= snapshot.holders()[i];
            } catch (RuntimeException | LinkageError e) {
                Logger.error("Resolving section models " + store.table, e);
            }
        }
        if (mask != null) MASK.set(mask);
    }

    private static boolean present(ModelStorage store, LevelChunkSection section, int index) {
        return store.hosts.contains(section.getBlockState(index & 15, index >>> 8, (index >>> 4) & 15).getBlock());
    }

    static ModelSection resolve(ModelStorage store, ModelSection old, List<ModelSection.Entry> fresh,
                                LevelChunkSection section, int x, int y, int z) {
        if (fresh == null && (old == null || old.entries().isEmpty())) return old;
        if (!section.maybeHas(state -> store.hosts.contains(state.getBlock()))) {
            return old == null || old.entries().isEmpty() ? old : ModelSection.of(x, y, z, List.of());
        }
        // A missing BE packet is not a deletion. Only drop entries whose host really disappeared.
        var merged = new HashMap<Integer, ModelSection.Entry>();
        if (fresh != null) for (var entry : fresh) {
            if (present(store, section, entry.index())) merged.put(entry.index(), entry);
        }
        if (old != null) {
            for (var entry : old.entries()) if (present(store, section, entry.index()))
                merged.putIfAbsent(entry.index(), entry);
            if (merged.size() == old.entries().size() && old.entries().stream().allMatch(e -> e.equals(merged.get(e.index()))))
                return old;
        } else if (merged.isEmpty()) return null;
        return ModelSection.of(x, y, z, merged.values());
    }

    public static long[] activeHolders() { return stores.isEmpty() ? null : MASK.get(); }
    public static void endSection() { if (!stores.isEmpty()) MASK.remove(); }
}
