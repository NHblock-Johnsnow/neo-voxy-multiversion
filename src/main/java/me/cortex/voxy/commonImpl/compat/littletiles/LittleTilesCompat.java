package me.cortex.voxy.commonImpl.compat.littletiles;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.core.registries.BuiltInRegistries;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class LittleTilesCompat {
    public static final boolean ENABLED = ModList.get().isLoaded("littletiles");
    private static final int RESOLUTION = 8;
    private static final ThreadLocal<long[]> ACTIVE_HOLDERS = new ThreadLocal<>();
    private static volatile Access access;
    private static volatile boolean reflectionFailed;

    public record Material(BlockState state, int color) {}
    public record SectionSnapshot(int sx, int sy, int sz, List<Material> materials, TileBoxes data, long[] holders) {
        public boolean sameContent(SectionSnapshot other) {
            return this == other || data != null && other.data != null && materials.equals(other.materials) && data.same(other.data);
        }

        public boolean empty() {
            return data == TileBoxes.EMPTY;
        }
    }

    public static final class CapturedChunk {
        private final Map<Integer, SectionSnapshot> sections;
        private CapturedChunk(Map<Integer, SectionSnapshot> sections) { this.sections = sections; }
        public SectionSnapshot section(int y) {
            return sections.get(y);
        }
    }

    private LittleTilesCompat() {}

    public static CapturedChunk capture(LevelChunk chunk, java.util.Collection<BlockEntity> entities) {
        Access a = captureAccess(chunk, entities);
        if (a == null) return null;
        Map<Integer, Builder> grouped = null;
        for (BlockEntity be : entities) {
            if (!a.beClass.isInstance(be)) continue;
            int y = be.getBlockPos().getY() >> 4;
            if (grouped == null) grouped = new HashMap<>();
            Builder builder = grouped.computeIfAbsent(y, h -> new Builder(chunk.getPos().x, h, chunk.getPos().z));
            builder.accept(a, be);
        }
        if (grouped == null) return null;
        var result = new HashMap<Integer, SectionSnapshot>(grouped.size());
        grouped.forEach((y, b) -> {
            if (!b.failed) result.put(y, b.finish());
        });
        return new CapturedChunk(result);
    }

    public static SectionSnapshot captureSection(LevelChunk chunk, int y, java.util.Collection<BlockEntity> entities) {
        Access a = captureAccess(chunk, entities);
        if (a == null) return null;
        Builder builder = null;
        for (BlockEntity be : entities) {
            if (!a.beClass.isInstance(be) || be.getBlockPos().getY() >> 4 != y) continue;
            if (builder == null) builder = new Builder(chunk.getPos().x, y, chunk.getPos().z);
            builder.accept(a, be);
            if (builder.failed) return null;
        }
        return builder == null ? null : builder.finish();
    }

    private static Access captureAccess(LevelChunk chunk, java.util.Collection<BlockEntity> entities) {
        if (!ENABLED || chunk == null || reflectionFailed || entities.isEmpty()) return null;
        try {
            return access();
        } catch (ReflectiveOperationException | LinkageError failure) {
            reflectionFailed = true;
            Logger.error("Unsupported LittleTiles API", failure);
            return null;
        }
    }

    private static int localIndex(BlockEntity be) {
        var p = be.getBlockPos();
        return (p.getX() & 15) | (p.getZ() & 15) << 4 | (p.getY() & 15) << 8;
    }

    private static volatile long lastWarning;

    private static void warn(BlockEntity be, Exception failure) {
        long now = System.nanoTime();
        if (now - lastWarning > 10_000_000_000L || lastWarning == 0) {
            lastWarning = now;
            Logger.error("Reading LittleTiles at " + be.getBlockPos(), failure);
        }
    }

    public static void beginSection(LittleTilesIndex index, Object task, SectionSnapshot snapshot,
                                    LevelChunkSection section, int x, int y, int z) {
        if (index != null) index.apply(LittleTilesStore.key(x, y, z), task, snapshot, section, x, y, z);
    }

    static boolean hasTiles(LevelChunkSection section) {
        return section != null && section.maybeHas(LittleTilesCompat::isLittleTilesState);
    }

    public static long[] scanSectionHolders(LevelChunkSection section) {
        if (section == null || section.hasOnlyAir() || !hasTiles(section)) return null;
        long[] bits = null;
        for (int i = 0; i < 4096; i++) {
            if (!isLittleTilesState(section.getBlockState(i & 15, i >>> 8, (i >>> 4) & 15))) continue;
            if (bits == null) bits = new long[64];
            bits[i >>> 6] |= 1L << (i & 63);
        }
        return bits;
    }

    static void activate(SectionSnapshot snapshot) {
        if (!snapshot.empty()) ACTIVE_HOLDERS.set(snapshot.holders());
    }

    public static SectionSnapshot empty(int x, int y, int z) {
        return new SectionSnapshot(x, y, z, List.of(), TileBoxes.EMPTY, null);
    }

    static SectionSnapshot retainPresentHolders(SectionSnapshot snapshot, LevelChunkSection section) {
        if (section == null || snapshot.empty()) return snapshot;
        var data = snapshot.data();
        TileBoxes.Builder filtered = null;
        int offset = 0;
        for (int group : data.groups()) {
            int i = group & 4095, length = group >>> 12;
            boolean keep = isLittleTilesState(section.getBlockState(i & 15, i >>> 8, i >> 4 & 15));
            if (!keep && filtered == null) {
                filtered = new TileBoxes.Builder();
                for (int previous : data.groups()) {
                    if (previous == group) break;
                    filtered.group(previous & 4095, previous >>> 12);
                }
                for (int j = 0; j < offset; j++) filtered.append(data.boxes()[j]);
            } else if (keep && filtered != null) {
                filtered.group(i, length);
                for (int j = 0; j < length; j++) filtered.append(data.boxes()[offset + j]);
            }
            offset += length;
        }
        if (filtered == null) return snapshot;
        var kept = filtered.finish();
        return new SectionSnapshot(snapshot.sx(), snapshot.sy(), snapshot.sz(), snapshot.materials(), kept, kept.holders());
    }

    static void publish(SectionStorage storage, SectionSnapshot snapshot, boolean saved) {
        if (FMLEnvironment.dist.isClient()) {
            try {
                me.cortex.voxy.client.compat.littletiles.LittleTilesDistantRenderer.accept(storage, snapshot, saved);
            } catch (Throwable t) {
                Logger.error("Publishing LittleTiles LOD section", t);
            }
        }
    }

    private static final class Blocks {
        static final java.util.Set<net.minecraft.world.level.block.Block> HOLDERS = new java.util.HashSet<>();
        static {
            for (String name : List.of("tiles", "tiles_ticking", "tiles_rendered", "tiles_ticking_rendered")) {
                BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("littletiles", name))
                        .ifPresent(HOLDERS::add);
            }
        }
    }

    public static boolean isLittleTilesState(BlockState state) {
        return Blocks.HOLDERS.contains(state.getBlock());
    }

    public static void endSection() {
        if (ENABLED) ACTIVE_HOLDERS.remove();
    }

    public static long[] activeHolders() {
        return ENABLED ? ACTIVE_HOLDERS.get() : null;
    }

    private static Access access() throws ReflectiveOperationException {
        Access a = access;
        if (a != null) return a;
        synchronized (LittleTilesCompat.class) {
            if (access == null) access = new Access();
            return access;
        }
    }

    private static final class Access {
        final Class<?> beClass = Class.forName("team.creative.littletiles.common.block.entity.BETiles");
        final Method unloaded = optionalUnloadCheck();

        private Method optionalUnloadCheck() {
            try {
                return beClass.getMethod("unloaded");
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }
        final Method getGrid = beClass.getMethod("getGrid");
        final Method allTiles = beClass.getMethod("allTiles");
        final Field gridCount;
        final Field pairValue;
        final Method tileState;
        final Field tileColor;
        final Field minX, minY, minZ, maxX, maxY, maxZ;

        Access() throws ReflectiveOperationException {
            Class<?> grid = Class.forName("team.creative.littletiles.common.grid.LittleGrid");
            gridCount = grid.getField("count");
            Class<?> pair = Class.forName("team.creative.creativecore.common.util.type.list.Pair");
            pairValue = pair.getField("value");
            Class<?> tile = Class.forName("team.creative.littletiles.common.block.little.tile.LittleTile");
            tileState = tile.getMethod("getState");
            tileColor = tile.getField("color");
            Class<?> box = Class.forName("team.creative.littletiles.common.math.box.LittleBox");
            minX = box.getField("minX"); minY = box.getField("minY"); minZ = box.getField("minZ");
            maxX = box.getField("maxX"); maxY = box.getField("maxY"); maxZ = box.getField("maxZ");
        }
    }

    private static final class Builder {
        boolean failed;
        final int sx, sy, sz;
        final TileBoxes.Builder boxes = new TileBoxes.Builder();
        final Map<Material, Integer> palette = new HashMap<>();
        final List<Material> materials = new ArrayList<>();

        Builder(int sx, int sy, int sz) { this.sx = sx; this.sy = sy; this.sz = sz; }

        void accept(Access a, BlockEntity be) {
            if (failed) return;
            try {
                if (be.isRemoved() || a.unloaded != null && (boolean) a.unloaded.invoke(be)) failed = true;
                else capture(a, be);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                failed = true;
                warn(be, failure);
            }
        }

        void capture(Access a, BlockEntity be) throws ReflectiveOperationException {
            int holderIndex = localIndex(be);
            Object grid = a.getGrid.invoke(be);
            int count = Math.max(1, a.gridCount.getInt(grid));
            var level = be.getLevel();
            int sky = level == null ? 15 : level.getBrightness(net.minecraft.world.level.LightLayer.SKY, be.getBlockPos());
            int block = level == null ? 0 : level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, be.getBlockPos());
            int light = (Math.min(15, sky) << 4) | Math.min(15, block);
            for (Object pair : (Iterable<?>) a.allTiles.invoke(be)) {
                Object tile = a.pairValue.get(pair);
                Material material = new Material((BlockState) a.tileState.invoke(tile), a.tileColor.getInt(tile));
                int materialId = palette.computeIfAbsent(material, value -> {
                    materials.add(value);
                    return materials.size() - 1;
                });
                for (Object box : (Iterable<?>) tile) {
                    int x0 = quantizeMin(a.minX.getInt(box), count), y0 = quantizeMin(a.minY.getInt(box), count), z0 = quantizeMin(a.minZ.getInt(box), count);
                    int x1 = quantizeMax(a.maxX.getInt(box), count), y1 = quantizeMax(a.maxY.getInt(box), count), z1 = quantizeMax(a.maxZ.getInt(box), count);
                    for (int y = y0; y < y1; y++) for (int z = z0; z < z1; z++) {
                        int row = (y << 6) | (z << 3);
                        Arrays.fill(boxes.cells, row + x0, row + x1, materialId + 1);
                    }
                }
            }
            boxes.finishBlock(holderIndex, light);
        }

        SectionSnapshot finish() {
            TileBoxes data = boxes.finish();
            return new SectionSnapshot(sx, sy, sz, List.copyOf(materials), data, data.holders());
        }

        private static int quantizeMin(int value, int count) {
            return Math.clamp((value * RESOLUTION) / count, 0, RESOLUTION - 1);
        }
        private static int quantizeMax(int value, int count) {
            return Math.clamp((value * RESOLUTION + count - 1) / count, 1, RESOLUTION);
        }
    }
}
