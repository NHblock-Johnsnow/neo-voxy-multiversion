package me.cortex.voxy.commonImpl.compat.mekanism;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用机械（Mekanism / Mekanism Generators 等）特殊与大型机器的区段采集与持久化桥接。
 * 按 BlockState 缓存判定结果，未安装 Mekanism 时所有入口直接短路返回。
 */
public final class MekanismCompat {
    public static final boolean ENABLED = ModList.get().isLoaded("mekanism")
            || ModList.get().isLoaded("mekanismgenerators")
            || ModList.get().isLoaded("mekmm")
            || ModList.get().isLoaded("evolvedmekanism");

    private static final ConcurrentHashMap<BlockState, Boolean> SPECIAL_STATE_CACHE = new ConcurrentHashMap<>();
    private static final ThreadLocal<long[]> ACTIVE_HOLDERS = new ThreadLocal<>();

    public record MachineEntry(int localIndex, short stateIdx, byte light) {}

    public record SectionSnapshot(int sx, int sy, int sz, List<BlockState> statePalette,
                                  List<MachineEntry> entries, long[] holders) {}

    public static final class CapturedChunk {
        private final Map<Integer, SectionSnapshot> sections;
        private CapturedChunk(Map<Integer, SectionSnapshot> sections) { this.sections = sections; }
        public SectionSnapshot section(int sectionY) { return this.sections.get(sectionY); }
    }

    private MekanismCompat() {}

    public static boolean isSpecialMachineState(BlockState state) {
        if (!ENABLED || state == null) return false;
        Boolean cached = SPECIAL_STATE_CACHE.get(state);
        if (cached != null) return cached;
        boolean special = computeSpecialState(state);
        SPECIAL_STATE_CACHE.putIfAbsent(state, special);
        return special;
    }

    private static boolean computeSpecialState(BlockState state) {
        if (!state.hasBlockEntity()) return false;
        RenderShape shape = state.getRenderShape();
        if (shape == RenderShape.INVISIBLE) return false;
        var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String ns = key.getNamespace();
        if (!ns.startsWith("mekanism") && !ns.equals("mekmm") && !ns.equals("evolvedmekanism")) return false;
        if (isTransmitterPath(key.getPath())) return false;
        if (shape == RenderShape.ENTITYBLOCK_ANIMATED) return true;
        return !state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                || !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                || Bounding.has(state);
    }

    // 满碰撞机器也可能通过占位方块扩展模型。只在状态缓存未命中时查询。
    private static final class Bounding {
        private static final java.lang.invoke.MethodHandle HAS = resolve();

        private static java.lang.invoke.MethodHandle resolve() {
            try {
                String base = "mekanism.common.block.attribute.";
                var method = Class.forName(base + "Attribute").getMethod("has", BlockState.class, Class.class);
                return java.lang.invoke.MethodHandles.insertArguments(
                        java.lang.invoke.MethodHandles.publicLookup().unreflect(method), 1, Class.forName(base + "AttributeHasBounding"));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        static boolean has(BlockState state) {
            if (HAS == null) return false;
            try {
                return (boolean) HAS.invokeExact(state);
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static boolean isTransmitterPath(String path) {
        return path.endsWith("_universal_cable") || path.endsWith("_mechanical_pipe")
                || path.endsWith("_pressurized_tube") || path.endsWith("_logistical_transporter")
                || path.endsWith("_thermodynamic_conductor")
                || path.equals("diversion_transporter") || path.equals("restrictive_transporter");
    }

    public static CapturedChunk capture(LevelChunk chunk, java.util.Collection<BlockEntity> entities) {
        if (!ENABLED || chunk == null || entities.isEmpty()) return null;
        Map<Integer, SectionBuilder> grouped = null;
        for (BlockEntity be : entities) {
            BlockState state = be.getBlockState();
            if (!isSpecialMachineState(state)) continue;
            BlockPos pos = be.getBlockPos();
            int sy = pos.getY() >> 4;
            if (grouped == null) grouped = new HashMap<>();
            SectionBuilder builder = grouped.get(sy);
            if (builder == null) {
                builder = new SectionBuilder(chunk.getPos().x, sy, chunk.getPos().z);
                grouped.put(sy, builder);
            }
            builder.add(pos, state, sampleLight(chunk, pos));
        }
        if (grouped == null || grouped.isEmpty()) return null;
        var out = new HashMap<Integer, SectionSnapshot>(grouped.size() * 2);
        for (var e : grouped.entrySet()) out.put(e.getKey(), e.getValue().finish());
        return new CapturedChunk(out);
    }

    public static void beginSection(SectionStorage storage, SectionSnapshot snapshot, LevelChunkSection section,
                                    int sx, int sy, int sz) {
        if (!ENABLED) return;
        boolean restoring = false;
        if (snapshot == null) {
            if (section != null && section.maybeHas(MekanismCompat::isSpecialMachineState)) {
                snapshot = MekanismStore.load(storage, sx, sy, sz);
                if (snapshot == null) { ACTIVE_HOLDERS.remove(); return; }
                restoring = true;
            } else {
                ACTIVE_HOLDERS.remove();
                if (!MekanismStore.clearIfPresent(storage, sx, sy, sz)) return;
                if (FMLEnvironment.dist.isClient()) {
                    try {
                        me.cortex.voxy.client.compat.mekanism.MekanismDistantRenderer.accept(storage,
                                new SectionSnapshot(sx, sy, sz, List.of(), List.of(), new long[64]));
                    } catch (Throwable t) {
                        Logger.error("Publishing Mekanism LOD section", t);
                    }
                }
                return;
            }
        }
        SectionSnapshot positioned = snapshot.sx() == sx && snapshot.sy() == sy && snapshot.sz() == sz
                ? snapshot
                : new SectionSnapshot(sx, sy, sz, snapshot.statePalette(), snapshot.entries(), snapshot.holders());
        SectionSnapshot retained = retainPresentHolders(positioned, section);
        if (retained.entries().isEmpty()) ACTIVE_HOLDERS.remove();
        else ACTIVE_HOLDERS.set(retained.holders());
        if (!restoring || retained != positioned) MekanismStore.save(storage, retained);
        if (FMLEnvironment.dist.isClient()) {
            try {
                me.cortex.voxy.client.compat.mekanism.MekanismDistantRenderer.accept(storage, retained);
            } catch (Throwable t) {
                Logger.error("Publishing Mekanism LOD section", t);
            }
        }
    }

    public static void endSection() {
        if (ENABLED) ACTIVE_HOLDERS.remove();
    }

    public static long[] activeHolders() {
        return ENABLED ? ACTIVE_HOLDERS.get() : null;
    }

    private static SectionSnapshot retainPresentHolders(SectionSnapshot snapshot, LevelChunkSection section) {
        if (section == null) return snapshot;
        long[] holders = snapshot.holders();
        long[] retained = null;
        boolean any = false;
        for (int word = 0; word < holders.length; word++) {
            long bits = holders[word];
            while (bits != 0) {
                int bit = Long.numberOfTrailingZeros(bits);
                int idx = (word << 6) | bit;
                if (isSpecialMachineState(section.getBlockState(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15))) {
                    any = true;
                } else {
                    if (retained == null) retained = holders.clone();
                    retained[word] &= ~(1L << bit);
                }
                bits &= bits - 1;
            }
        }
        if (retained == null) return snapshot;
        if (!any) return new SectionSnapshot(snapshot.sx(), snapshot.sy(), snapshot.sz(), List.of(), List.of(), retained);
        var entries = new ArrayList<MachineEntry>(snapshot.entries().size());
        for (MachineEntry e : snapshot.entries()) {
            int idx = e.localIndex();
            if ((retained[idx >>> 6] & (1L << (idx & 63))) != 0) entries.add(e);
        }
        return new SectionSnapshot(snapshot.sx(), snapshot.sy(), snapshot.sz(),
                snapshot.statePalette(), List.copyOf(entries), retained);
    }

    private static byte sampleLight(LevelChunk chunk, BlockPos pos) {
        try {
            var level = chunk.getLevel();
            if (level == null) return (byte) 0xF0;
            var engine = level.getLightEngine();
            int sky = Math.clamp(engine.getLayerListener(LightLayer.SKY).getLightValue(pos), 0, 15);
            if (sky == 0) {
                sky = Math.clamp(engine.getLayerListener(LightLayer.SKY).getLightValue(pos.above()), 0, 15);
            }
            int block = Math.clamp(engine.getLayerListener(LightLayer.BLOCK).getLightValue(pos), 0, 15);
            return (byte) ((sky << 4) | block);
        } catch (Throwable ignored) {
            return (byte) 0xF0;
        }
    }

    private static final class SectionBuilder {
        private final int sx, sy, sz;
        private final List<BlockState> palette = new ArrayList<>();
        private final Map<BlockState, Short> stateIndex = new HashMap<>();
        private final List<MachineEntry> entries = new ArrayList<>();
        private final long[] holders = new long[64];

        SectionBuilder(int sx, int sy, int sz) { this.sx = sx; this.sy = sy; this.sz = sz; }

        void add(BlockPos pos, BlockState state, byte light) {
            Short idx = this.stateIndex.get(state);
            if (idx == null) {
                if (this.palette.size() >= Short.MAX_VALUE) return;
                idx = (short) this.palette.size();
                this.palette.add(state);
                this.stateIndex.put(state, idx);
            }
            int localIndex = (pos.getX() & 15) | ((pos.getZ() & 15) << 4) | ((pos.getY() & 15) << 8);
            this.holders[localIndex >>> 6] |= 1L << (localIndex & 63);
            this.entries.add(new MachineEntry(localIndex, idx, light));
        }

        SectionSnapshot finish() {
            return new SectionSnapshot(this.sx, this.sy, this.sz,
                    List.copyOf(this.palette), List.copyOf(this.entries), this.holders);
        }
    }
}
