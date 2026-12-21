package me.cortex.voxy.commonImpl.compat.ae2;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 应用能源 2（AE2）线缆总线采集与生命周期桥接。
 * 统一通过 CableBusContainer + ClassValue 方法缓存采集，未安装 AE2 时所有入口直接短路。
 */
public final class Ae2Compat {
    private static final Direction[] DIRECTIONS = Direction.values();
    public static final boolean ENABLED = ModList.get().isLoaded("ae2");
    public static final byte CABLE_NONE = 0, CABLE_GLASS = 1, CABLE_COVERED = 2,
            CABLE_SMART = 3, CABLE_DENSE_COVERED = 4, CABLE_DENSE_SMART = 5;
    public static final int DEFAULT_FLUFIX_RGB = 0x895CA8;
    public static final byte COLOR_FLUIX = 16;

    private static final String[] COLOR_NAMES = {
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
            "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black", "fluix"
    };
    private static final int[] COLOR_RGB = {
            0xDBDBDB, 0xF9801D, 0xC74EBD, 0x3AB3DA, 0xFED83D, 0x80C71F, 0xF38BAA, 0x474F52,
            0x9D9D97, 0x169C9C, 0x8932B8, 0x3C44AA, 0x835432, 0x5E7C16, 0xB02E26, 0x1D1D21,
            DEFAULT_FLUFIX_RGB
    };
    private static final Map<String, Byte> COLOR_IDS = Map.ofEntries(
            Map.entry("WHITE", (byte) 0), Map.entry("ORANGE", (byte) 1), Map.entry("MAGENTA", (byte) 2),
            Map.entry("LIGHT_BLUE", (byte) 3), Map.entry("YELLOW", (byte) 4), Map.entry("LIME", (byte) 5),
            Map.entry("PINK", (byte) 6), Map.entry("GRAY", (byte) 7), Map.entry("LIGHT_GRAY", (byte) 8),
            Map.entry("CYAN", (byte) 9), Map.entry("PURPLE", (byte) 10), Map.entry("BLUE", (byte) 11),
            Map.entry("BROWN", (byte) 12), Map.entry("GREEN", (byte) 13), Map.entry("RED", (byte) 14),
            Map.entry("BLACK", (byte) 15));

    private static final ResourceLocation CABLE_BUS_ID = ResourceLocation.fromNamespaceAndPath("ae2", "cable_bus");
    private static final ThreadLocal<long[]> ACTIVE_HOLDERS = new ThreadLocal<>();
    private static volatile Block cableBusBlock;
    private static volatile boolean cableBusResolved;
    private static volatile Access access;
    private static volatile boolean reflectionFailed;

    public record CableEntry(int localIndex, byte cableType, byte connections, byte parts, byte light,
                             byte colorId, int colorRgb, byte facadeMask, short[] facades, short[] partItems) {}

    public record SectionSnapshot(int sx, int sy, int sz, List<BlockState> facadePalette,
                                  List<Item> partPalette, List<CableEntry> entries, long[] holders) {}

    public static final class CapturedChunk {
        private final Map<Integer, SectionSnapshot> sections;
        private CapturedChunk(Map<Integer, SectionSnapshot> sections) { this.sections = sections; }
        public SectionSnapshot section(int sectionY) { return this.sections.get(sectionY); }
    }

    private Ae2Compat() {}

    public static String colorName(byte colorId) {
        int idx = colorId & 0xFF;
        return idx < COLOR_NAMES.length ? COLOR_NAMES[idx] : "fluix";
    }

    public static boolean isCableBusState(BlockState state) {
        if (!ENABLED || state == null) return false;
        if (!cableBusResolved) {
            cableBusBlock = BuiltInRegistries.BLOCK.getOptional(CABLE_BUS_ID).orElse(null);
            cableBusResolved = true;
        }
        return cableBusBlock != null && state.getBlock() == cableBusBlock;
    }

    public static CapturedChunk capture(LevelChunk chunk, java.util.Collection<BlockEntity> entities) {
        if (!ENABLED || chunk == null || reflectionFailed || entities.isEmpty()) return null;
        Map<Integer, SectionBuilder> grouped = null;
        try {
            Access a = null;
            for (BlockEntity be : entities) {
                if (!isCableBusState(be.getBlockState())) continue;
                if (a == null) a = access(be);
                BlockPos pos = be.getBlockPos();
                int sy = pos.getY() >> 4;
                if (grouped == null) grouped = new HashMap<>();
                SectionBuilder builder = grouped.get(sy);
                if (builder == null) {
                    builder = new SectionBuilder(chunk.getPos().x, sy, chunk.getPos().z);
                    grouped.put(sy, builder);
                }
                builder.capture(a, be, chunk, pos);
            }
            if (grouped == null || grouped.isEmpty()) return null;
            var result = new HashMap<Integer, SectionSnapshot>(grouped.size() * 2);
            for (var e : grouped.entrySet()) result.put(e.getKey(), e.getValue().finish());
            return new CapturedChunk(result);
        } catch (Throwable t) {
            reflectionFailed = true;
            Logger.error("AE2 compatibility disabled: unsupported AE2 cable bus API", t);
            return null;
        }
    }

    public static void beginSection(SectionStorage storage, SectionSnapshot snapshot, LevelChunkSection section,
                                    int sx, int sy, int sz) {
        if (!ENABLED) return;
        boolean restoring = false;
        if (snapshot == null) {
            if (section != null && section.maybeHas(Ae2Compat::isCableBusState)) {
                snapshot = Ae2Store.load(storage, sx, sy, sz);
                if (snapshot == null) { ACTIVE_HOLDERS.remove(); return; }
                restoring = true;
            } else {
                ACTIVE_HOLDERS.remove();
                if (!Ae2Store.clearIfPresent(storage, sx, sy, sz)) return;
                if (FMLEnvironment.dist.isClient()) {
                    try {
                        me.cortex.voxy.client.compat.ae2.Ae2DistantRenderer.accept(storage,
                                new SectionSnapshot(sx, sy, sz, List.of(), List.of(), List.of(), new long[64]));
                    } catch (Throwable t) {
                        Logger.error("Publishing AE2 LOD section", t);
                    }
                }
                return;
            }
        }
        SectionSnapshot positioned = snapshot.sx() == sx && snapshot.sy() == sy && snapshot.sz() == sz
                ? snapshot
                : new SectionSnapshot(sx, sy, sz, snapshot.facadePalette(), snapshot.partPalette(),
                        snapshot.entries(), snapshot.holders());
        SectionSnapshot retained = retainPresentHolders(positioned, section);
        if (retained.entries().isEmpty()) ACTIVE_HOLDERS.remove();
        else ACTIVE_HOLDERS.set(retained.holders());
        if (!restoring || retained != positioned) Ae2Store.save(storage, retained);
        if (FMLEnvironment.dist.isClient()) {
            try {
                me.cortex.voxy.client.compat.ae2.Ae2DistantRenderer.accept(storage, retained);
            } catch (Throwable t) {
                Logger.error("Publishing AE2 LOD section", t);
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
                int index = (word << 6) | bit;
                if (isCableBusState(section.getBlockState(index & 15, (index >>> 8) & 15, (index >>> 4) & 15))) {
                    any = true;
                } else {
                    if (retained == null) retained = holders.clone();
                    retained[word] &= ~(1L << bit);
                }
                bits &= bits - 1;
            }
        }
        if (retained == null) return snapshot;
        if (!any) return new SectionSnapshot(snapshot.sx(), snapshot.sy(), snapshot.sz(),
                List.of(), List.of(), List.of(), retained);
        var entries = new ArrayList<CableEntry>(snapshot.entries().size());
        for (CableEntry e : snapshot.entries()) {
            int idx = e.localIndex();
            if ((retained[idx >>> 6] & (1L << (idx & 63))) != 0) entries.add(e);
        }
        return new SectionSnapshot(snapshot.sx(), snapshot.sy(), snapshot.sz(),
                snapshot.facadePalette(), snapshot.partPalette(), List.copyOf(entries), retained);
    }

    private static Access access(BlockEntity be) {
        Access cur = access;
        if (cur != null) return cur;
        synchronized (Ae2Compat.class) {
            if (access == null) access = new Access(be.getClass());
            return access;
        }
    }

    private static final class SectionBuilder {
        private final int sx, sy, sz;
        private final List<BlockState> facadePalette = new ArrayList<>();
        private final Map<BlockState, Short> facadeIndex = new HashMap<>();
        private final List<Item> partPalette = new ArrayList<>();
        private final Map<Item, Short> partIndex = new HashMap<>();
        private final List<CableEntry> entries = new ArrayList<>();
        private final long[] holders = new long[64];

        private SectionBuilder(int sx, int sy, int sz) { this.sx = sx; this.sy = sy; this.sz = sz; }

        private void capture(Access a, BlockEntity be, LevelChunk chunk, BlockPos pos) throws ReflectiveOperationException {
            int localIndex = (pos.getX() & 15) | ((pos.getZ() & 15) << 4) | ((pos.getY() & 15) << 8);
            this.holders[localIndex >>> 6] |= 1L << (localIndex & 63);

            Object container = a.getCableBus != null ? a.getCableBus.invoke(be) : be;
            if (container == null || a.getPart == null) return;

            byte cableType = CABLE_NONE, colorId = COLOR_FLUIX, connections = 0;
            int colorRgb = DEFAULT_FLUFIX_RGB;
            Object center = a.getPart.invoke(container, (Object) null);
            if (center != null) {
                CenterAccess ca = a.centerAccess.get(center.getClass());
                cableType = ca.resolveType(center);
                Object colorObj = ca.getColor != null ? ca.getColor.invoke(center) : null;
                colorId = mapColorId(colorObj);
                colorRgb = mapColorRgb(colorObj, colorId, a);
                connections = ca.resolveConnections(center);
            }

            byte parts = 0, facadeMask = 0;
            short[] facades = null, partItems = null;
            Object facadeContainer = a.getFacadeContainer != null ? a.getFacadeContainer.invoke(container) : null;
            Method fcGetFacade = facadeContainer != null ? a.resolveGetFacade(facadeContainer.getClass()) : null;

            for (Direction dir : DIRECTIONS) {
                int d = dir.get3DDataValue();
                Object sidePart = a.getPart.invoke(container, dir);
                if (sidePart != null) {
                    parts |= (byte) (1 << d);
                    Item item = a.resolvePartItem(sidePart);
                    if (item != null && item != Items.AIR) {
                        if (partItems == null) { partItems = new short[6]; Arrays.fill(partItems, (short) -1); }
                        partItems[d] = registerPalette(item, this.partPalette, this.partIndex);
                    }
                }
                if (fcGetFacade != null) {
                    BlockState fs = a.extractBlockState(fcGetFacade.invoke(facadeContainer, dir));
                    if (fs != null && !fs.isAir()) {
                        facadeMask |= (byte) (1 << d);
                        if (facades == null) facades = new short[6];
                        short idx = registerPalette(fs, this.facadePalette, this.facadeIndex);
                        facades[d] = idx < 0 ? 0 : idx;
                    }
                }
            }
            if (cableType == CABLE_NONE && parts == 0 && facadeMask == 0) return;
            this.entries.add(new CableEntry(localIndex, cableType, connections, parts, sampleLight(chunk, pos),
                    colorId, colorRgb, facadeMask, facades, partItems));
        }

        private static <T> short registerPalette(T val, List<T> palette, Map<T, Short> index) {
            Short existing = index.get(val);
            if (existing != null) return existing;
            if (palette.size() >= Short.MAX_VALUE) return -1;
            short idx = (short) palette.size();
            palette.add(val);
            index.put(val, idx);
            return idx;
        }

        private SectionSnapshot finish() {
            return new SectionSnapshot(this.sx, this.sy, this.sz,
                    List.copyOf(this.facadePalette), List.copyOf(this.partPalette),
                    List.copyOf(this.entries), this.holders);
        }
    }

    private static byte sampleLight(LevelChunk chunk, BlockPos pos) {
        try {
            var level = chunk.getLevel();
            if (level == null) return (byte) 0xF0;
            var engine = level.getLightEngine();
            int sky = Math.clamp(engine.getLayerListener(LightLayer.SKY).getLightValue(pos), 0, 15);
            int block = Math.clamp(engine.getLayerListener(LightLayer.BLOCK).getLightValue(pos), 0, 15);
            return (byte) ((sky << 4) | block);
        } catch (Throwable ignored) {
            return (byte) 0xF0;
        }
    }

    private static byte mapCableType(Object typeObj) {
        if (typeObj == null) return CABLE_NONE;
        String name = (typeObj instanceof Enum<?> e ? e.name() : typeObj.toString()).toUpperCase(Locale.ROOT);
        if (name.contains("DENSE")) return name.contains("SMART") ? CABLE_DENSE_SMART : CABLE_DENSE_COVERED;
        if (name.contains("SMART")) return CABLE_SMART;
        if (name.contains("COVERED")) return CABLE_COVERED;
        return name.contains("GLASS") ? CABLE_GLASS : CABLE_NONE;
    }

    private static byte mapColorId(Object colorObj) {
        if (colorObj == null) return COLOR_FLUIX;
        String name = colorObj instanceof Enum<?> e ? e.name() : colorObj.toString();
        return COLOR_IDS.getOrDefault(name, COLOR_FLUIX);
    }

    private static int mapColorRgb(Object colorObj, byte colorId, Access a) {
        if (colorObj != null) {
            Field f = a.resolveMediumVariant(colorObj.getClass());
            if (f != null) {
                try { return f.getInt(colorObj) & 0xFFFFFF; } catch (Throwable ignored) {}
            }
        }
        return COLOR_RGB[colorId & 0xFF];
    }

    private static final class CenterAccess {
        final byte classCableType;
        final Method getType, getColor, isConnected;

        CenterAccess(Class<?> type) {
            String name = type.getSimpleName();
            if (name.contains("Dense")) this.classCableType = name.contains("Smart") ? CABLE_DENSE_SMART : CABLE_DENSE_COVERED;
            else if (name.contains("Smart")) this.classCableType = CABLE_SMART;
            else if (name.contains("Covered")) this.classCableType = CABLE_COVERED;
            else if (name.contains("Glass")) this.classCableType = CABLE_GLASS;
            else this.classCableType = CABLE_NONE;
            Method m = findMethod(type, "getCableConnectionType");
            this.getType = m != null ? m : findMethod(type, "getCableType");
            this.getColor = findMethod(type, "getCableColor");
            this.isConnected = findMethod(type, "isConnected", Direction.class);
        }

        byte resolveType(Object center) {
            if (this.classCableType == CABLE_DENSE_SMART || this.classCableType == CABLE_DENSE_COVERED) {
                return this.classCableType;
            }
            if (this.getType != null) {
                try {
                    byte mapped = mapCableType(this.getType.invoke(center));
                    if (mapped != CABLE_NONE) return mapped;
                } catch (Throwable ignored) {}
            }
            return this.classCableType;
        }

        byte resolveConnections(Object center) {
            if (this.isConnected == null) return 0;
            byte mask = 0;
            try {
                for (Direction dir : DIRECTIONS) {
                    if (Boolean.TRUE.equals(this.isConnected.invoke(center, dir))) mask |= (byte) (1 << dir.get3DDataValue());
                }
            } catch (Throwable ignored) {}
            return mask;
        }
    }

    private static final class Access {
        final Method getCableBus, getPart, getFacadeContainer;
        final ClassValue<CenterAccess> centerAccess = new ClassValue<>() {
            @Override protected CenterAccess computeValue(Class<?> type) { return new CenterAccess(type); }
        };
        private final ClassValue<Method> getPartItem = methodCache("getPartItem");
        private final ClassValue<Method> getFacade = methodCache("getFacade", Direction.class);
        private final ClassValue<Method> getBlockState = new ClassValue<>() {
            @Override protected Method computeValue(Class<?> type) {
                for (String n : new String[]{"getTextureState", "getBlockState"}) {
                    Method m = findMethod(type, n);
                    if (m != null && BlockState.class.isAssignableFrom(m.getReturnType())) return m;
                }
                return null;
            }
        };
        private volatile Field mediumField;
        private volatile boolean mediumFieldResolved;

        Access(Class<?> beClass) {
            this.getCableBus = findMethod(beClass, "getCableBus");
            Class<?> cc = this.getCableBus != null ? this.getCableBus.getReturnType() : beClass;
            this.getPart = findMethod(cc, "getPart", Direction.class);
            this.getFacadeContainer = findMethod(cc, "getFacadeContainer");
        }

        Method resolveGetFacade(Class<?> type) { return this.getFacade.get(type); }

        Item resolvePartItem(Object part) throws ReflectiveOperationException {
            Method m = this.getPartItem.get(part.getClass());
            return m != null && m.invoke(part) instanceof ItemLike il ? il.asItem() : null;
        }

        BlockState extractBlockState(Object raw) throws ReflectiveOperationException {
            if (raw == null) return null;
            if (raw instanceof BlockState bs) return bs;
            Method m = this.getBlockState.get(raw.getClass());
            return m != null && m.invoke(raw) instanceof BlockState bs ? bs : null;
        }

        Field resolveMediumVariant(Class<?> colorClass) {
            if (!this.mediumFieldResolved) {
                try { this.mediumField = colorClass.getField("mediumVariant"); } catch (ReflectiveOperationException ignored) {}
                this.mediumFieldResolved = true;
            }
            return this.mediumField;
        }

        private static ClassValue<Method> methodCache(String name, Class<?>... params) {
            return new ClassValue<>() {
                @Override protected Method computeValue(Class<?> type) { return findMethod(type, name, params); }
            };
        }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        try { return type.getMethod(name, params); } catch (ReflectiveOperationException ignored) { return null; }
    }
}
