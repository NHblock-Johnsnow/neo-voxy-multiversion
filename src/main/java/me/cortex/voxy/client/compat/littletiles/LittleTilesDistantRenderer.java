package me.cortex.voxy.client.compat.littletiles;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.MeshUploadBudget;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.SectionHandoff;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.model.data.ModelData;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

import static org.lwjgl.opengl.GL11C.GL_ALWAYS;
import static org.lwjgl.opengl.GL11C.GL_BLEND;
import static org.lwjgl.opengl.GL11C.GL_CULL_FACE;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_EQUAL;
import static org.lwjgl.opengl.GL11C.GL_KEEP;
import static org.lwjgl.opengl.GL11C.GL_ONE;
import static org.lwjgl.opengl.GL11C.GL_ONE_MINUS_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_REPLACE;
import static org.lwjgl.opengl.GL11C.GL_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL14C.glBlendFuncSeparate;
import static org.lwjgl.opengl.GL11C.glDepthFunc;
import static org.lwjgl.opengl.GL11C.glDepthMask;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL11C.glStencilFunc;
import static org.lwjgl.opengl.GL11C.glStencilOp;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindBufferBase;
import static org.lwjgl.opengl.GL30C.glBindBufferRange;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL30C.glGetIntegeri;
import static org.lwjgl.opengl.GL32C.glGetInteger64i;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_SIZE;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_START;

/** LittleTiles 微方块快照的索引、异步加载/烘焙和远景绘制。 */
public final class LittleTilesDistantRenderer implements LodPipelineHooks.Renderer, LodPipelineHooks.TranslucentRenderer {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int BUCKET_SHIFT = 3;
    private static final int BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int BAKE_THREADS = Runtime.getRuntime().availableProcessors() < 8 ? 1 : 2;
    private static final int MAX_PRELOADED = 32;
    private static final int MAX_LOADS_IN_FLIGHT = 8;
    private static final int MAX_BAKES_IN_FLIGHT = 4;
    private static final int MAX_BAKE_CHECKS_PER_TICK = 32;
    private static final int BASELINE_CHUNKS_PER_TICK = 8;
    private static final double CANDIDATE_PADDING = 58.0;
    private static final double IN_VANILLA_PRIORITY_PENALTY = 1.0e15;
    private static final long MISSING_CACHE_SENTINEL = Long.MIN_VALUE;
    private static final int SPRITE_SSBO_SLOT = 1;
    private static final ThreadLocal<TileMesher> THREAD_MESHER = ThreadLocal.withInitial(TileMesher::new);
    private static volatile LittleTilesDistantRenderer active;

    private final IdentityHashMap<SectionStorage, Long2ObjectLinkedOpenHashMap<Update>> updates = new IdentityHashMap<>();
    private final ConcurrentLinkedQueue<LoadResult> completedLoads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BakeResult> completedBakes = new ConcurrentLinkedQueue<>();
    private final MeshUploadBudget<BakeResult> uploads = new MeshUploadBudget<>(
            completedBakes, this::prepareUpload, this::upload, this::schedulePending);
    private volatile int worldGeneration;
    private boolean bakingEnabled;
    private double uploadRadiusSq;
    private final Long2ObjectOpenHashMap<Entry> sections = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet deletedSections = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<LongLinkedOpenHashSet> spatialBuckets = new Long2ObjectOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<Entry> candidates = new ReferenceLinkedOpenHashSet<>();
    private final NativeDepthProtection.Candidates<Entry> nativeCandidates = new NativeDepthProtection.Candidates<>();
    private int opaqueCount, translucentCount;
    private final HashSet<Entry> residentMeshes = new HashSet<>();
    private final PriorityQueue<Entry> loadQueue = new PriorityQueue<>(
            Comparator.<Entry>comparingDouble(e -> e.loadPriority).thenComparingLong(e -> e.key));
    private final HashSet<Entry> queuedLoad = new HashSet<>();
    private final LongLinkedOpenHashSet loading = new LongLinkedOpenHashSet();
    private final ReferenceLinkedOpenHashSet<Entry> readyToBakeQueue = new ReferenceLinkedOpenHashSet<>();
    private final TreeSet<Entry> retries = new TreeSet<>(
            Comparator.<Entry>comparingLong(e -> e.retryAfterNanos).thenComparingLong(e -> e.key));
    private final TreeSet<Entry> readRetries = new TreeSet<>(retries.comparator());
    private final HashSet<Entry> queuedBake = new HashSet<>();
    private final LongLinkedOpenHashSet baking = new LongLinkedOpenHashSet();
    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Voxy LittleTiles loader");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final ExecutorService bakeExecutor;
    private final IdentityHashMap<BlockState, Visual> visuals = new IdentityHashMap<>();
    private final TiledSpriteTable spriteTable = new TiledSpriteTable();
    private final Reference2LongOpenHashMap<BlockState> sectionStateCache = new Reference2LongOpenHashMap<>();
    private Object cachedShaderIds;
    private long lastLoadFailWarnNanos;
    private SectionStorage storage;
    private KeyBaseline baseline;
    private WorldEngine boundEngine;
    private ClientLevel level;
    private boolean storageLoaded;
    private int lastBucketX = Integer.MIN_VALUE, lastBucketZ = Integer.MIN_VALUE;
    private int lastRefreshX = Integer.MIN_VALUE, lastRefreshY = Integer.MIN_VALUE, lastRefreshZ = Integer.MIN_VALUE;
    private boolean pressure;
    private volatile Vec3 candidateCenter;
    private double vanillaReach;
    private double lastCandidateDistance = -1;
    private boolean candidatesDirty = true;

    public LittleTilesDistantRenderer() {
        var threadIndex = new AtomicInteger(1);
        this.bakeExecutor = Executors.newFixedThreadPool(BAKE_THREADS, r -> {
            Thread thread = new Thread(r, "Voxy LittleTiles baker-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        this.sectionStateCache.defaultReturnValue(MISSING_CACHE_SENTINEL);
        active = this;
    }

    public static void accept(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot, boolean saved) {
        LittleTilesDistantRenderer renderer = active;
        if (renderer != null) {
            synchronized (renderer.updates) {
                long key = LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
                var queue = renderer.updates.computeIfAbsent(storage, ignored -> new Long2ObjectLinkedOpenHashMap<>());
                // 只对已经落盘的非空数据卸载载荷。
                if (saved && !snapshot.empty() && queue.size() >= MAX_PRELOADED) snapshot = marker(key);
                queue.put(key, new Update(snapshot, saved));
            }
        }
    }

    public static void checkpointActive() {
        LittleTilesDistantRenderer renderer = active;
        if (renderer != null) renderer.checkpoint();
    }

    // ---- 生命周期与候选区段 -------------------------------------------

    @SubscribeEvent
    public void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            cancelBaseline();
            pauseBakes();
            return;
        }
        var engine = WorldIdentifier.ofEngineNullable(mc.level);
        if (engine == null || !engine.isLive()) {
            cancelBaseline();
            pauseBakes();
            return;
        }
        if (this.boundEngine != engine || this.level != mc.level) {
            bindStorage(engine, mc.level);
        }
        if (!this.storageLoaded) {
            startBaseline(engine);
        }

        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double maxDistance = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantLittleTilesMaxChunks);
        double prefetchDistanceSq = (maxDistance + CANDIDATE_PADDING) * (maxDistance + CANDIDATE_PADDING);
        boolean enabled = VoxyConfig.CONFIG.isRenderingEnabled() && VoxyConfig.CONFIG.distantLittleTiles;
        Vec3 updateCenter = enabled ? (candidateCenter != null ? candidateCenter : camera) : null;

        // 先消费实时更新与 key 基线，再刷新候选集，确保首帧即可获得 candidateCenter 并按距离排序。
        int drainedUpdates = drainUpdates(this.baseline == null ? 256 : 192, updateCenter, prefetchDistanceSq);
        if (drainedUpdates < 256) {
            drainBaseline(updateCenter, prefetchDistanceSq);
        }
        if (enabled && !sections.isEmpty()) {
            refreshCandidates(camera, maxDistance, prefetchDistanceSq);
            camera = candidateCenter;
        } else {
            candidatesDirty = true;
        }
        if (!enabled) {
            pauseBakes();
            return;
        }
        bakingEnabled = true;
        uploadRadiusSq = prefetchDistanceSq;
        drainCompletedLoads(camera, prefetchDistanceSq);
        if (completedBakes.isEmpty()) schedulePending();
        else uploads.ready();
    }

    private void schedulePending() {
        var center = candidateCenter;
        if (center == null) return;
        scheduleLoads(center.x, center.y, center.z, uploadRadiusSq);
        scheduleBakes(center.x, center.y, center.z, uploadRadiusSq);
    }

    private void bindStorage(WorldEngine engine, ClientLevel level) {
        synchronized (this.updates) {
            cancelBaseline();
            boolean sameLevel = this.level == level;
            var previous = sameLevel && this.boundEngine != null && this.boundEngine.isLive() ? this.boundEngine : null;
            var carried = new Long2ObjectOpenHashMap<LittleTilesCompat.SectionSnapshot>();
            if (sameLevel) {
                for (var entry : this.sections.long2ObjectEntrySet()) {
                    var snapshot = entry.getValue().snapshot;
                    if (snapshot.data() != null || previous != null) carried.put(entry.getLongKey(), snapshot);
                }
                // 已消费的删除也要迁移，不能让新存储的旧快照复活。
                for (long key : this.deletedSections) {
                    carried.put(key, LittleTilesCompat.empty(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key)));
                }
            }
            var incoming = updates.remove(engine.storage);
            var outgoing = updates.remove(this.storage);
            if (sameLevel && outgoing != null) {
                outgoing.long2ObjectEntrySet().forEach(e -> {
                    var snap = e.getValue().snapshot;
                    if (snap.data() != null || previous != null) carried.put(e.getLongKey(), snap);
                    else carried.remove(e.getLongKey());
                });
            }
            updates.clear();
            clearMeshes();
            this.level = level;
            this.storage = engine.storage;
            this.boundEngine = engine;
            startBaseline(engine);
            if (incoming != null) {
                updates.put(engine.storage, incoming);
                incoming.keySet().forEach((long key) -> carried.remove(key));
            }
            if (engine.littleTiles != null) {
                carried.long2ObjectEntrySet().removeIf(e -> !engine.littleTiles.reserveMigration(e.getLongKey(), e.getValue()));
            } else {
                carried.clear();
            }
            if (!carried.isEmpty()) {
                for (var entry : carried.long2ObjectEntrySet()) {
                    if (entry.getValue().empty()) this.deletedSections.add(entry.getLongKey());
                }
                boolean acquired = false, heldPrevious = false;
                try {
                    engine.acquireRef();
                    acquired = true;
                    if (previous != null) {
                        previous.acquireRef();
                        heldPrevious = true;
                    }
                    loadExecutor.execute(() -> {
                        try {
                            var it = carried.long2ObjectEntrySet().iterator();
                            while (it.hasNext()) {
                                var entry = it.next();
                                var token = entry.getValue();
                                var snapshot = token.data() != null ? token
                                        : LittleTilesStore.load(previous.storage, token.sx(), token.sy(), token.sz());
                                engine.littleTiles.migrate(entry.getLongKey(), token, snapshot);
                                it.remove();
                            }
                        } finally {
                            releaseReservations(engine, carried);
                            releaseEngines(engine, previous);
                        }
                    });
                } catch (RuntimeException | Error e) {
                    releaseReservations(engine, carried);
                    if (acquired) releaseEngines(engine, heldPrevious ? previous : null);
                    if (!(e instanceof RejectedExecutionException)) throw e;
                    Logger.error("Scheduling LittleTiles storage migration", e);
                }
            }
        }
    }

    private static void releaseEngines(WorldEngine engine, WorldEngine previous) {
        try {
            if (previous != null) previous.releaseRef();
        } finally {
            engine.releaseRef();
        }
    }

    private static void releaseReservations(WorldEngine engine, Long2ObjectOpenHashMap<LittleTilesCompat.SectionSnapshot> pending) {
        for (var e : pending.long2ObjectEntrySet()) engine.littleTiles.finish(e.getLongKey(), e.getValue());
    }

    @Override
    public void onResourceReload() {
        this.visuals.clear();
        this.cachedShaderIds = null;
        this.sectionStateCache.clear();
        // 旧异步结果沿用现有代次门禁丢弃，仍占额度直到实际完成。
        this.worldGeneration++;
        for (var entry : sections.values()) {
            entry.readFailures = 0;
            entry.bakeComplete = false;
        }
        readRetries.clear();
        this.loadQueue.clear();
        this.queuedLoad.clear();
        this.readyToBakeQueue.clear();
        this.queuedBake.clear();
        this.retries.clear();
        for (Entry entry : residentMeshes) closeMeshes(entry);
        this.residentMeshes.clear();
        this.spriteTable.reset();
        this.candidatesDirty = true;
        discardCompleted();
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        checkpoint();
        clearMeshes();
        this.spriteTable.free();
        this.storage = null;
        this.boundEngine = null;
        this.level = null;
        this.storageLoaded = false;
        synchronized (updates) { updates.clear(); }
    }

    // ---- 绘制 ----------------------------------------------------------

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantLittleTiles || level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (!batch.section(s.sx(), s.sy(), s.sz())) continue;
            long[] holders = entry.holders;
            if (holders == null && !entry.holdersScanned) {
                holders = scanLiveHolders(level, s.sx(), s.sy(), s.sz());
                if (holders != null) {
                    entry.holders = holders;
                    entry.holdersScanned = true;
                } else if (isChunkLoaded(level, s.sx(), s.sz())) {
                    entry.holdersScanned = true;
                }
            }
            if (holders != null) batch.holders(holders);
        }
    }

    private static boolean isChunkLoaded(ClientLevel level, int sx, int sz) {
        return level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false) != null;
    }

    private static long[] scanLiveHolders(ClientLevel level, int sx, int sy, int sz) {
        if (sy < level.getMinSection() || sy >= level.getMaxSection()) return null;
        LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (chunk == null) return null;
        return LittleTilesCompat.scanSectionHolders(chunk.getSection(level.getSectionIndexFromSectionY(sy)));
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        renderMeshes(pipeline, viewport, depthFunc, false);
    }

    @Override
    public void renderTranslucent(AbstractRenderPipeline pipeline,
                                  Viewport<?> viewport, int depthFunc) {
        renderMeshes(pipeline, viewport, depthFunc, true);
    }

    private void renderMeshes(AbstractRenderPipeline pipeline,
                              Viewport<?> viewport, int depthFunc, boolean translucent) {
        if ((translucent ? translucentCount : opaqueCount) == 0 || this.candidates.isEmpty()
                || !VoxyConfig.CONFIG.isRenderingEnabled() || !VoxyConfig.CONFIG.distantLittleTiles) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;

        // 与 NativeDepthProtection.Batch.section() 使用完全一致的方形交接边界，避免外环重叠或闪烁。
        double nativeReach = mc.options.getEffectiveRenderDistance() * 16.0 + 24.0;
        double maxDistance = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantLittleTilesMaxChunks);
        double maxDistanceSq = maxDistance * maxDistance;
        boolean bound = false;
        boolean curved = false;
        boolean ssboBound = false;
        int prevGenericSsbo = 0, prevSlotSsbo = 0;
        long prevSlotStart = 0L, prevSlotSize = 0L;
        try {
            for (Entry entry : this.candidates) {
                var source = entry.snapshot;
                DistantMesh mesh = translucent ? entry.translucentMesh : entry.opaqueMesh;
                if (mesh == null) continue;
                double ox = source.sx() * 16.0, oy = source.sy() * 16.0, oz = source.sz() * 16.0;
                double dx = ox + 8.0 - viewport.cameraX;
                double dy = oy + 8.0 - viewport.cameraY;
                double dz = oz + 8.0 - viewport.cameraZ;
                if (dx * dx + dy * dy + dz * dz > maxDistanceSq) continue;
                if (Math.abs(dx) <= nativeReach && Math.abs(dz) <= nativeReach
                        && SectionHandoff.vanillaOwns(source.sx(), source.sy(), source.sz())) continue;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!bound) {
                    if (translucent) {
                        glDisable(GL_CULL_FACE);
                        glEnable(GL_BLEND);
                        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                        pipeline.setupAndBindTranslucent(viewport);
                    } else {
                        glEnable(GL_CULL_FACE);
                        glDisable(GL_BLEND);
                        pipeline.setupAndBindOpaque(viewport);
                    }
                    DistantShaders.forTiledPipeline(pipeline, translucent).bind();
                    DistantShaders.bindTextures();
                    prevGenericSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
                    prevSlotSsbo = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, SPRITE_SSBO_SLOT);
                    prevSlotStart = prevSlotSsbo == 0 ? 0L : glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, SPRITE_SSBO_SLOT);
                    prevSlotSize = prevSlotSsbo == 0 ? 0L : glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, SPRITE_SSBO_SLOT);
                    this.spriteTable.bind(SPRITE_SSBO_SLOT);
                    ssboBound = true;
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(depthFunc);
                    glDepthMask(true);
                    glEnable(GL_STENCIL_TEST);
                    if (translucent) {
                        // postOpaquePreTranslucent 已将原版不透明像素（stencil==0）的深度重置为 FAR，
                        // 半透明通道必须严格遵守 bit0 模板契约，防止后方半透明 LOD 穿透原版实心几何。
                        glStencilFunc(GL_EQUAL, 1, 0x1);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
                    } else {
                        glStencilFunc(GL_ALWAYS, 3, 0xFF);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    }
                    bound = true;
                }
                pipeline.staticMeshes.submit(pipeline, viewport, mesh, curved);
            }
            if (bound) {
                pipeline.staticMeshes.flush(pipeline, viewport);
                glBindVertexArray(0);
                glUseProgram(0);
            }
        } finally {
            if (bound) {
                glStencilFunc(GL_EQUAL, 1, 0x1);
                glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            }
            if (ssboBound) {
                if (prevSlotSsbo != 0 && prevSlotSize > 0) {
                    glBindBufferRange(GL_SHADER_STORAGE_BUFFER, SPRITE_SSBO_SLOT, prevSlotSsbo, prevSlotStart, prevSlotSize);
                } else {
                    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, SPRITE_SSBO_SLOT, prevSlotSsbo);
                }
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevGenericSsbo);
            }
        }
    }

    // ---- CPU 烘焙与材质采样 -------------------------------------------

    private static CpuMeshes bake(LittleTilesCompat.SectionSnapshot snapshot, MaterialSample[] materials) {
        TileMesher mesher = THREAD_MESHER.get();
        mesher.prepare(materials.length);
        boolean[] transparent = mesher.translucent;
        boolean[] nonOccluding = mesher.nonOccluding;
        for (int i = 0; i < materials.length; i++) {
            transparent[i] = materials[i].translucent;
            nonOccluding[i] = materials[i].nonOccluding;
        }
        var out = new Output(materials);
        boolean ok = false;
        try {
            mesher.load(snapshot.data());
            mesher.emit(out);
            var opaque = out.opaque == null ? null : out.opaque.assemble();
            try {
                if (opaque != null && opaque.quadCount >= 12) bakeLevels(mesher, out, opaque);
                var result = new CpuMeshes(opaque, out.transparent == null ? null : out.transparent.assemble());
                ok = true;
                return result;
            } catch (Throwable failure) {
                if (opaque != null) opaque.free();
                throw failure;
            }
        } finally {
            if (ok) mesher.release();
            else THREAD_MESHER.remove();
            if (out.opaque != null) out.opaque.discard();
            if (out.transparent != null) out.transparent.discard();
        }
    }

    private static void bakeLevels(TileMesher mesher, Output out, DistantMeshBuilder.CpuMesh base) {
        float[] grids = new float[4];
        int[][] levels = new int[4][];
        int count = 0, previous = base.quadCount;
        out.bounds = base;
        for (float step = 0.25f; step <= 2 && previous >= 12 && mesher.reduce(); step *= 2) {
            out.step = step;
            out.limit = previous / 2;
            out.quads = 0;
            out.opaque = null;
            mesher.emit(out);
            if (out.quads > out.limit) {
                out.opaque.discard();
                out.opaque = null;
                continue;
            }
            if (out.opaque == null) break;
            var mesh = out.opaque.assemble();
            try {
                previous = mesh.quadCount;
                // 原生选择器给出 2、4、8、16，微体素边长是对应值的八分之一。
                grids[count] = step * 8;
                levels[count++] = mesh.copyVertices();
            } finally {
                mesh.free();
            }
        }
        if (count > 0) base.setVoxelLevels(Arrays.copyOf(grids, count), Arrays.copyOf(levels, count));
    }

    private static final class Output implements TileMesher.Faces {
        private static final float[] SHADE = {0.5f, 1, 0.8f, 0.8f, 0.6f, 0.6f};
        final MaterialSample[] materials;
        DistantMeshBuilder opaque, transparent;
        DistantMeshBuilder.CpuMesh bounds;
        float step = 0.125f;
        int limit = Integer.MAX_VALUE, quads;

        Output(MaterialSample[] materials) { this.materials = materials; }

        @Override
        public boolean exceeded() { return quads > limit; }

        @Override
        public void face(int side, int plane, int u, int v, int w, int h, int id, int light) {
            if (++quads > limit) return;
            var m = materials[id];
            DistantMeshBuilder builder;
            if (m.translucent) {
                if (transparent == null) transparent = new DistantMeshBuilder(false);
                builder = transparent;
            } else {
                if (opaque == null) opaque = new DistantMeshBuilder(false);
                builder = opaque;
            }
            // U×V 分别指向下、南、西，反面按相反顺序输出。
            boolean forward = side == 0 || side == 3 || side == 4;
            int tint = (m.tintedFaces & (1 << side)) != 0 ? m.tintedTint : m.baseTint;
            float spriteId = m.spriteIds[side];
            float spriteFlags = m.spriteFlags[side];
            for (int i = 0; i < 4; i++) {
                int j = forward ? i : (4 - i) & 3;
                float a = (j == 1 || j == 2 ? u + w : u) * step;
                float b = (j >= 2 ? v + h : v) * step;
                float p = plane * step;
                float x = side >= 4 ? p : a, y = side < 2 ? p : b, z = side < 2 ? b : side < 4 ? p : a;
                if (bounds != null) {
                    x = Math.clamp(x, bounds.minX, bounds.maxX);
                    y = Math.clamp(y, bounds.minY, bounds.maxY);
                    z = Math.clamp(z, bounds.minZ, bounds.maxZ);
                }
                builder.rawVertex(x, y, z, spriteId, spriteFlags, light >>> 4, Math.max(light & 15, m.emission),
                        SHADE[side], side, tint, m.alpha, m.customId);
            }
        }
    }

    private static int multiply(int a, int b) {
        return (((((a >> 16) & 255) * ((b >> 16) & 255) / 255) & 255) << 16)
                | (((((a >> 8) & 255) * ((b >> 8) & 255) / 255) & 255) << 8)
                | (((a & 255) * (b & 255) / 255) & 255);
    }

    private record Visual(int[] spriteIds, int[] spriteFlags, int tintedFaces,
                          boolean translucent, boolean nonOccluding, int customId) {}

    private static int defaultOrient(int face) {
        return switch (face) {
            case 0 -> 4;
            case 1 -> 0;
            case 2 -> 6;
            case 3 -> 4;
            case 4 -> 4;
            case 5 -> 6;
            default -> 0;
        };
    }

    private static float quadArea2D(BakedQuad quad, int face) {
        int[] v = quad.getVertices();
        float p0 = Float.intBitsToFloat(v[face < 4 ? 0 : 2]);
        float q0 = Float.intBitsToFloat(v[face < 2 ? 2 : 1]);
        float sum = 0.0f;
        float pp = p0, pq = q0;
        for (int i = 1; i <= 4; i++) {
            int base = (i & 3) * 8;
            float p = Float.intBitsToFloat(v[base + (face < 4 ? 0 : 2)]);
            float q = Float.intBitsToFloat(v[base + (face < 2 ? 2 : 1)]);
            sum += pp * q - p * pq;
            pp = p;
            pq = q;
        }
        return Math.abs(sum) * 0.5f;
    }

    private static int deriveOrient(BakedQuad quad, int face, TextureAtlasSprite sprite) {
        float du = sprite.getU1() - sprite.getU0();
        float dv = sprite.getV1() - sprite.getV0();
        if (Math.abs(du) < 1e-9f || Math.abs(dv) < 1e-9f) return defaultOrient(face);
        float invDu = 1.0f / du;
        float invDv = 1.0f / dv;
        int[] verts = quad.getVertices();
        int pOff = face < 4 ? 0 : 2;
        int qOff = face < 2 ? 2 : 1;
        float sUp = 0.0f, sUq = 0.0f, sVp = 0.0f, sVq = 0.0f;
        for (int i = 0; i < 4; i++) {
            int a = i * 8;
            int b = ((i + 1) & 3) * 8;
            float dp = Float.intBitsToFloat(verts[b + pOff]) - Float.intBitsToFloat(verts[a + pOff]);
            float dq = Float.intBitsToFloat(verts[b + qOff]) - Float.intBitsToFloat(verts[a + qOff]);
            float nu = (Float.intBitsToFloat(verts[b + 4]) - Float.intBitsToFloat(verts[a + 4])) * invDu;
            float nv = (Float.intBitsToFloat(verts[b + 5]) - Float.intBitsToFloat(verts[a + 5])) * invDv;
            sUp += nu * dp;
            sUq += nu * dq;
            sVp += nv * dp;
            sVq += nv * dq;
        }
        float straight = Math.abs(sUp) + Math.abs(sVq);
        float swapped = Math.abs(sUq) + Math.abs(sVp);
        if (Math.max(straight, swapped) < 1e-4f) return defaultOrient(face);
        if (straight >= swapped) {
            return (sUp < 0.0f ? 2 : 0) | (sVq < 0.0f ? 4 : 0);
        }
        return 1 | (sUq < 0.0f ? 2 : 0) | (sVp < 0.0f ? 4 : 0);
    }

    private static Visual visual(BlockState state, Object shaderIds, TiledSpriteTable sprites) {
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        var data = ModelData.EMPTY;
        int[] spriteIds = new int[6], spriteFlags = new int[6];
        var random = RandomSource.create(42);
        var layers = model.getRenderTypes(state, random, data);
        boolean translucent = false, cutout = false;
        for (var layer : layers) {
            if (layer == RenderType.translucent()) translucent = true;
            else if (layer == RenderType.cutout() || layer == RenderType.cutoutMipped()) cutout = true;
        }
        boolean nonOccluding = translucent || (cutout && !state.canOcclude());
        int tintedFaces = 0;
        BakedQuad[] fallback = null;
        for (Direction direction : DIRECTIONS) {
            int face = direction.get3DDataValue();
            BakedQuad bestQuad = null;
            float bestArea = 0.0f;
            for (var layer : layers) {
                random.setSeed(42);
                for (var quad : model.getQuads(state, direction, random, data, layer)) {
                    float area = quadArea2D(quad, face);
                    if (area > bestArea + 1e-4f) {
                        bestArea = area;
                        bestQuad = quad;
                    }
                }
            }
            if (bestQuad == null) {
                // 无方向面按朝向分组，每层只查询一次。
                if (fallback == null) {
                    fallback = new BakedQuad[6];
                    float[] areas = new float[6];
                    for (var layer : layers) {
                        random.setSeed(42);
                        for (var quad : model.getQuads(state, null, random, data, layer)) {
                            int side = quad.getDirection().get3DDataValue();
                            float area = quadArea2D(quad, side);
                            if (area > areas[side] + 1e-4f) {
                                areas[side] = area;
                                fallback[side] = quad;
                            }
                        }
                    }
                }
                bestQuad = fallback[face];
            }
            TextureAtlasSprite sprite = bestQuad != null ? bestQuad.getSprite() : model.getParticleIcon(data);
            if (bestQuad == null || bestQuad.isTinted()) tintedFaces |= 1 << face;
            int orient = bestQuad != null ? deriveOrient(bestQuad, face, sprite) : defaultOrient(face);
            int minDim = Math.max(1, Math.min(sprite.contents().width(), sprite.contents().height()));
            int maxMip = Math.clamp(31 - Integer.numberOfLeadingZeros(minDim), 0, 15);
            spriteFlags[face] = (maxMip << 3) | orient;
            spriteIds[face] = sprites.register(sprite.getU0(), sprite.getV0(),
                    sprite.getU1() - sprite.getU0(), sprite.getV1() - sprite.getV0());
        }
        return new Visual(spriteIds, spriteFlags, tintedFaces, translucent, nonOccluding, lookupShaderMaterialId(state, shaderIds));
    }

    private MaterialSample[] prepareMaterials(LittleTilesCompat.SectionSnapshot snapshot) {
        var mc = Minecraft.getInstance();
        Object shaderIds = currentShaderIds();
        if (shaderIds != this.cachedShaderIds) {
            // 仅清理 visuals 缓存，不能 reset spriteTable，避免显存中既有网格的 spriteId 失配。
            this.visuals.clear();
            this.cachedShaderIds = shaderIds;
        }
        var materials = snapshot.materials();
        var samples = new MaterialSample[materials.size()];
        var pos = new BlockPos(snapshot.sx() * 16 + 8, snapshot.sy() * 16 + 8, snapshot.sz() * 16 + 8);
        var cache = this.sectionStateCache;
        try {
            BlockState lastState = null;
            Visual lastVisual = null;
            int lastBlockTint = -1;
            int lastEmission = 0;
            for (int i = 0; i < samples.length; i++) {
                var material = materials.get(i);
                BlockState state = material.state();
                if (state != lastState) {
                    lastState = state;
                    lastVisual = this.visuals.get(state);
                    if (lastVisual == null) {
                        lastVisual = visual(state, shaderIds, this.spriteTable);
                        this.visuals.put(state, lastVisual);
                    }
                    long packed = cache.getLong(state);
                    if (packed == MISSING_CACHE_SENTINEL) {
                        lastBlockTint = mc.getBlockColors().getColor(state, mc.level, pos, 0);
                        lastEmission = Math.clamp(state.getLightEmission(mc.level, pos), 0, 15);
                        cache.put(state, (lastBlockTint & 0xFFFFFFFFL) | ((long) lastEmission << 32));
                    } else {
                        lastBlockTint = (int) packed;
                        lastEmission = (int) (packed >>> 32);
                    }
                }
                int color = material.color();
                int alpha = (color >>> 24) & 0xFF;
                int baseTint = color & 0xFFFFFF;
                int tintedTint = lastBlockTint != -1 ? multiply(baseTint, lastBlockTint) : baseTint;
                boolean translucent = lastVisual.translucent || alpha < 255;
                boolean nonOccluding = lastVisual.nonOccluding || alpha < 255;
                samples[i] = new MaterialSample(lastVisual.spriteIds, lastVisual.spriteFlags,
                        baseTint, tintedTint, lastVisual.tintedFaces, alpha, translucent, nonOccluding,
                        lastEmission, lastVisual.customId);
            }
            return samples;
        } finally {
            cache.clear();
        }
    }

    private static Object currentShaderIds() {
        try {
            if (!IrisUtil.IRIS_INSTALLED) return null;
            return net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.getBlockStateIds();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int lookupShaderMaterialId(BlockState state, Object shaderIds) {
        if (shaderIds == null) return 0;
        try {
            @SuppressWarnings("unchecked")
            var ids = (it.unimi.dsi.fastutil.objects.Object2IntMap<BlockState>) shaderIds;
            return ids.containsKey(state) ? ids.getInt(state) : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // ---- 候选索引、双阶段异步队列与资源回收 -------------------------

    private void refreshCandidates(Vec3 center, double maxDistance, double maxDistanceSq) {
        double cameraX = center.x, cameraY = center.y, cameraZ = center.z;
        int refreshX = (int) Math.floor(cameraX);
        int refreshY = (int) Math.floor(cameraY);
        int refreshZ = (int) Math.floor(cameraZ);
        int bucketX = Math.floorDiv(refreshX, BUCKET_BLOCKS), bucketZ = Math.floorDiv(refreshZ, BUCKET_BLOCKS);
        boolean tight = DistantMesh.memoryPressure();
        if (tight == pressure && !this.candidatesDirty && !nativeCandidates.needsRefresh() && bucketX == this.lastBucketX && bucketZ == this.lastBucketZ
                && maxDistance == this.lastCandidateDistance && Math.abs(refreshY - this.lastRefreshY) < 32
                && Math.abs(refreshX - this.lastRefreshX) < 32
                && Math.abs(refreshZ - this.lastRefreshZ) < 32) return;

        int radius = Math.max(1, (int) Math.ceil((maxDistance + CANDIDATE_PADDING) / BUCKET_BLOCKS) + 1);
        pressure = tight;
        candidateCenter = center;
        vanillaReach = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0 + 24.0;
        nativeCandidates.reset(cameraX, cameraZ, 32);
        for (Entry entry : candidates) {
            boolean evictable = entry.saved && !entry.hasMesh() && entry.snapshot.data() != null;
            if (!evictable && entry.readFailures != 4) continue;
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) <= maxDistanceSq) continue;
            if (evictable) entry.unloadData();
            entry.readFailures = 0;
        }
        this.candidates.clear();
        this.loadQueue.clear();
        this.queuedLoad.clear();
        // 候选覆盖下一次刷新前的三轴位移，精确距离仍在绘制时裁剪。
        NearbyBuckets.forEach(this.spatialBuckets, bucketX, bucketZ, radius, keys -> {
            for (var it = keys.iterator(); it.hasNext();) {
                long key = it.nextLong();
                Entry entry = this.sections.get(key);
                if (entry == null) continue;
                double distSq = distanceSq(entry.snapshot, cameraX, cameraY, cameraZ);
                if (distSq > maxDistanceSq) continue;
                this.candidates.add(entry);
                nativeCandidates.offer(entry, entry.snapshot.sx(), entry.snapshot.sz());
                if (entry.bakeComplete) continue;
                if (entry.snapshot.data() != null) {
                    if (!this.baking.contains(key) && this.queuedBake.add(entry)) this.readyToBakeQueue.add(entry);
                } else if (entry.canRead() && !loading.contains(key) && queuedLoad.add(entry)) {
                    entry.loadPriority = computeLoadPriority(entry.snapshot, cameraX, cameraZ, distSq, vanillaReach);
                    this.loadQueue.add(entry);
                }
            }
        });

        double farSq = tight ? maxDistanceSq : (maxDistance + BUCKET_BLOCKS * 2.0) * (maxDistance + BUCKET_BLOCKS * 2.0);
        // resident 独立于可见候选，缓慢穿过保留带后仍能回收。
        for (var iterator = this.residentMeshes.iterator(); iterator.hasNext();) {
            Entry entry = iterator.next();
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > farSq) {
                closeMeshes(entry);
                if (entry.saved) entry.unloadFar();
                iterator.remove();
            }
        }
        this.lastBucketX = bucketX;
        this.lastBucketZ = bucketZ;
        this.lastRefreshX = refreshX;
        this.lastRefreshY = refreshY;
        this.lastRefreshZ = refreshZ;
        this.lastCandidateDistance = maxDistance;
        this.candidatesDirty = false;
    }

    private boolean preloadFull() {
        return queuedBake.size() + loading.size() + baking.size() >= MAX_PRELOADED;
    }

    private void scheduleLoads(double cameraX, double cameraY, double cameraZ, double maxDistanceSq) {
        if (loadQueue.isEmpty() && readRetries.isEmpty()) return;
        var engine = this.boundEngine;
        if (engine == null || !engine.isLive()) return;
        long now = System.nanoTime();
        while (!readRetries.isEmpty() && now - readRetries.first().retryAfterNanos >= 0) {
            Entry retry = readRetries.pollFirst();
            if (candidates.contains(retry) && !loading.contains(retry.key)) queueRead(retry);
            else retry.readFailures = 0;
        }
        while (this.loading.size() < MAX_LOADS_IN_FLIGHT
                && !preloadFull()
                && !this.loadQueue.isEmpty()) {
            Entry entry = this.loadQueue.poll();
            if (!this.queuedLoad.remove(entry)) continue;
            long key = entry.key;
            if (this.sections.get(key) != entry || entry.bakeComplete
                    || entry.snapshot.data() != null || this.loading.contains(key)) continue;
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) continue;
            int generation = this.worldGeneration;
            int revision = entry.revision;
            int sx = entry.snapshot.sx(), sy = entry.snapshot.sy(), sz = entry.snapshot.sz();
            engine.acquireRef();
            this.loading.add(key);
            try {
                this.loadExecutor.execute(() -> {
                    LittleTilesCompat.SectionSnapshot loaded = null;
                    var center = candidateCenter;
                    boolean valid = generation == worldGeneration && revision == entry.revision
                            && center != null && distanceSq(sx, sy, sz, center.x, center.y, center.z) <= maxDistanceSq;
                    ReadState state = ReadState.CANCELLED;
                    try {
                        if (valid) {
                            byte[] raw = engine.storage.getAux(LittleTilesStore.TABLE, key);
                            if (raw == null) state = ReadState.MISSING;
                            else {
                                loaded = LittleTilesStore.decode(raw);
                                state = loaded != null && loaded.sx() == sx && loaded.sy() == sy && loaded.sz() == sz
                                        ? ReadState.OK : ReadState.CORRUPT;
                            }
                        }
                    } catch (Exception failure) {
                        state = ReadState.IO;
                        Logger.error("Loading LittleTiles LOD snapshot", failure);
                    } finally {
                        try {
                            engine.releaseRef();
                        } finally {
                            completedLoads.add(new LoadResult(entry, generation, revision, loaded, state));
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                engine.releaseRef();
                this.loading.remove(key);
                retryRead(entry);
                Logger.error("Scheduling LittleTiles LOD load", e);
                break;
            }
        }
    }

    private void queueRead(Entry entry) {
        if (!queuedLoad.add(entry)) return;
        var c = candidateCenter;
        entry.loadPriority = computeLoadPriority(entry.snapshot, c.x, c.z, distanceSq(entry.snapshot, c.x, c.y, c.z), vanillaReach);
        loadQueue.add(entry);
    }

    private void retryRead(Entry entry) {
        if (++entry.readFailures > 3) return;
        int seconds = entry.readFailures == 1 ? 1 : entry.readFailures == 2 ? 5 : 30;
        entry.retryAfterNanos = System.nanoTime() + seconds * 1_000_000_000L;
        readRetries.add(entry);
    }

    private void drainCompletedLoads(Vec3 camera, double maxDistanceSq) {
        LoadResult r;
        while ((r = completedLoads.poll()) != null) {
            long key = r.owner.key;
            loading.remove(key);
            Entry entry = sections.get(key);
            if (entry == null || entry.bakeComplete || entry.snapshot.data() != null) continue;
            if (distanceSq(entry.snapshot, camera.x, camera.y, camera.z) > maxDistanceSq) {
                entry.readFailures = 0;
                continue;
            }
            // 旧任务只归还名额，重新安排当前区段。
            if (r.generation != worldGeneration || entry != r.owner || entry.revision != r.revision || r.state == ReadState.CANCELLED) {
                entry.readFailures = 0;
                queueRead(entry);
                continue;
            }
            if (r.state == ReadState.IO) {
                retryRead(entry);
                continue;
            }
            if (r.state != ReadState.OK) {
                entry.readFailures = -1;
                long now = System.nanoTime();
                if (now - lastLoadFailWarnNanos > 10_000_000_000L || lastLoadFailWarnNanos == 0L) {
                    lastLoadFailWarnNanos = now;
                    Logger.warn("LittleTiles LOD " + r.state + " at " + BlockPos.of(key));
                }
                continue;
            }
            entry.readFailures = 0;
            entry.snapshot = r.loaded;
            entry.holders = r.loaded.holders();
            entry.holdersScanned = true;
            entry.recordHash(r.loaded);
            if (!this.baking.contains(key) && this.queuedBake.add(entry)) this.readyToBakeQueue.add(entry);
        }
    }

    private void scheduleBakes(double cameraX, double cameraY, double cameraZ, double maxDistanceSq) {
        if (readyToBakeQueue.isEmpty() && retries.isEmpty()) return;
        int remaining = MAX_BAKE_CHECKS_PER_TICK;
        long now = System.nanoTime();
        while (remaining > 0 && !this.retries.isEmpty() && now - this.retries.first().retryAfterNanos >= 0) {
            Entry retry = this.retries.pollFirst();
            if (retry.snapshot.data() != null) this.readyToBakeQueue.add(retry);
            else this.queuedBake.remove(retry);
            remaining--;
        }
        while (remaining-- > 0 && this.baking.size() < MAX_BAKES_IN_FLIGHT && !this.readyToBakeQueue.isEmpty()) {
            Entry entry = this.readyToBakeQueue.removeFirst();
            this.queuedBake.remove(entry);
            long key = entry.key;
            if (this.sections.get(key) != entry || entry.bakeComplete || entry.snapshot.data() == null
                    || this.baking.contains(key)) continue;
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) continue;
            MaterialSample[] materials;
            try {
                materials = prepareMaterials(entry.snapshot);
            } catch (Throwable t) {
                Logger.error("Preparing LittleTiles LOD materials", t);
                retryBake(key, entry);
                continue;
            }
            int generation = this.worldGeneration;
            var snapshot = entry.snapshot;
            int revision = entry.revision;
            this.baking.add(key);
            try {
                this.bakeExecutor.execute(() -> {
                    CpuMeshes mesh = null;
                    var center = candidateCenter;
                    boolean valid = generation == worldGeneration && revision == entry.revision
                            && center != null && distanceSq(snapshot, center.x, center.y, center.z) <= maxDistanceSq;
                    try {
                        if (valid) mesh = bake(snapshot, materials);
                    } catch (Throwable failure) {
                        Logger.error("Baking LittleTiles LOD mesh", failure);
                    }
                    // 与清队列互斥，迟到结果只归还在途名额。
                    synchronized (completedBakes) {
                        if (generation != worldGeneration || revision != entry.revision) {
                            if (mesh != null) mesh.free();
                            completedBakes.add(new BakeResult(key, generation, null, null));
                        } else {
                            completedBakes.add(new BakeResult(key, generation, valid ? snapshot : null, mesh));
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                this.baking.remove(key);
                retryBake(key, entry);
                Logger.error("Scheduling LittleTiles LOD bake", e);
            }
        }
    }

    private long prepareUpload(BakeResult r) {
        Entry entry = this.sections.get(r.key);
        var mc = Minecraft.getInstance();
        var center = mc.gameRenderer.getMainCamera().getPosition();
        boolean nearby = entry != null && mc.level == this.level && VoxyConfig.CONFIG.isRenderingEnabled()
                && VoxyConfig.CONFIG.distantLittleTiles && distanceSq(entry.snapshot, center.x, center.y, center.z) <= this.uploadRadiusSq;
        if (!nearby || r.generation != this.worldGeneration || entry.snapshot != r.snapshot) {
            this.baking.remove(r.key);
            if (r.mesh != null) r.mesh.free();
            if (nearby && !entry.bakeComplete && entry.snapshot.data() != null && this.queuedBake.add(entry)) {
                this.readyToBakeQueue.add(entry);
            }
            return -1;
        }
        if (r.mesh == null) {
            this.baking.remove(r.key);
            retryBake(r.key, entry);
            return -1;
        }
        return (r.mesh.opaque == null ? 0L : r.mesh.opaque.byteSize())
                + (r.mesh.translucent == null ? 0L : r.mesh.translucent.byteSize());
    }

    private void upload(BakeResult result) {
        this.baking.remove(result.key);
        Entry entry = this.sections.get(result.key);
        DistantMesh opaque = null, translucent = null;
        try {
            try {
                opaque = DistantMeshBuilder.uploadStatic(result.mesh.opaque);
            } catch (Throwable failure) {
                if (result.mesh.translucent != null) result.mesh.translucent.free();
                throw failure;
            }
            translucent = DistantMeshBuilder.upload(result.mesh.translucent);
            closeMeshes(entry);
            if (opaque != null) opaqueCount++;
            if (translucent != null) translucentCount++;
            entry.opaqueMesh = opaque;
            entry.translucentMesh = translucent;
            entry.bakeComplete = true;
            // 网格已驻留显存，立即释放 CPU 侧快照但保留 holders 与内容哈希。
            if (entry.saved) entry.unloadData();
            if (entry.hasMesh()) this.residentMeshes.add(entry);
            else this.residentMeshes.remove(entry);
        } catch (Throwable t) {
            if (opaque != null) opaque.free();
            if (translucent != null) translucent.free();
            retryBake(result.key, entry);
            Logger.error("Uploading LittleTiles LOD mesh", t);
        }
    }

    private void pauseBakes() {
        if (!bakingEnabled && completedLoads.isEmpty() && completedBakes.isEmpty()) return;
        if (this.bakingEnabled) {
            this.bakingEnabled = false;
            this.worldGeneration++;
            this.candidatesDirty = true;
            this.loadQueue.clear();
            this.queuedLoad.clear();
            this.readyToBakeQueue.clear();
            this.retries.clear();
            this.queuedBake.clear();
        }
        discardCompleted();
    }

    private void discardCompleted() {
        this.uploads.reset();
        LoadResult load;
        while ((load = completedLoads.poll()) != null) {
            loading.remove(load.owner.key);
            load.owner.readFailures = 0;
            candidatesDirty = true;
        }
        synchronized (this.completedBakes) {
            BakeResult result;
            while ((result = this.completedBakes.poll()) != null) {
                this.baking.remove(result.key);
                if (result.mesh != null) result.mesh.free();
                this.candidatesDirty = true;
            }
        }
    }

    private void retryBake(long key, Entry entry) {
        if (this.sections.get(key) == entry && entry.snapshot.data() != null && this.queuedBake.add(entry)) {
            entry.retryAfterNanos = System.nanoTime() + 1_000_000_000L;
            this.retries.add(entry);
        }
    }

    private void addToSpatialIndex(long key, Entry entry) {
        long bucket = bucketKey(entry.snapshot.sx() >> BUCKET_SHIFT, entry.snapshot.sz() >> BUCKET_SHIFT);
        entry.bucket = bucket;
        this.spatialBuckets.computeIfAbsent(bucket, ignored -> new LongLinkedOpenHashSet()).add(key);
    }

    private void removeFromSpatialIndex(long key, Entry entry) {
        var keys = this.spatialBuckets.get(entry.bucket);
        if (keys != null) {
            keys.remove(key);
            if (keys.isEmpty()) this.spatialBuckets.remove(entry.bucket);
        }
        if (this.candidates.remove(entry)) this.nativeCandidates.remove(entry);
    }

    private static long bucketKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private void closeMeshes(Entry entry) {
        if (entry.opaqueMesh != null) {
            entry.opaqueMesh.free();
            entry.opaqueMesh = null;
            opaqueCount--;
        }
        if (entry.translucentMesh != null) {
            entry.translucentMesh.free();
            entry.translucentMesh = null;
            translucentCount--;
        }
        entry.bakeComplete = false;
    }

    private void clearMeshes() {
        this.visuals.clear();
        this.cachedShaderIds = null;
        this.sectionStateCache.clear();
        for (var entry : this.residentMeshes) closeMeshes(entry);
        this.residentMeshes.clear();
        this.spriteTable.reset();
        this.sections.clear();
        readRetries.clear();
        this.deletedSections.clear();
        this.spatialBuckets.clear();
        this.nativeCandidates.clear();
        this.candidates.clear();
        this.loadQueue.clear();
        this.queuedLoad.clear();
        this.readyToBakeQueue.clear();
        this.retries.clear();
        this.queuedBake.clear();
        this.worldGeneration++;
        this.lastBucketX = this.lastBucketZ = Integer.MIN_VALUE;
        this.lastRefreshX = this.lastRefreshY = this.lastRefreshZ = Integer.MIN_VALUE;
        this.lastCandidateDistance = -1;
        this.candidateCenter = null;
        this.candidatesDirty = true;
        discardCompleted();
    }

    private void checkpoint() {
        cancelBaseline();
        if (this.boundEngine == null || !this.boundEngine.isLive()) return;
        drainUpdates(Integer.MAX_VALUE, null, 0.0);
    }

    private int drainUpdates(int limit, Vec3 camera, double maxDistanceSq) {
        int applied = 0;
        while (applied < limit) {
            Update update;
            synchronized (updates) {
                // 丢弃旧世界迟到的发布，避免长期持有已关闭的存储。
                if (applied == 0 && updates.size() > 1) updates.keySet().removeIf(key -> key != storage);
                var queue = updates.get(storage);
                if (queue == null) {
                    if (!updates.isEmpty()) updates.clear();
                    break;
                }
                if (queue.isEmpty()) break;
                update = queue.removeFirst();
            }
            applied++;
            installSnapshot(update.snapshot, update.saved, camera, maxDistanceSq);
        }
        return applied;
    }

    private void installSnapshot(LittleTilesCompat.SectionSnapshot snapshot, boolean saved, Vec3 camera, double maxDistanceSq) {
        long key = LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz());

        Entry old = this.sections.get(key);
        if (old != null && snapshot.data() != null && !snapshot.empty() && old.matchesContent(snapshot)) {
            old.saved = saved;
            if (!saved && old.snapshot.data() == null) old.snapshot = snapshot;
            if (old.holders == null && snapshot.holders() != null) {
                old.holders = snapshot.holders();
                old.holdersScanned = true;
            }
            return;
        }
        if (old != null) {
            // 标记替换标记时保留已有队列位置，避免重复入堆。
            if (snapshot.empty()) this.queuedLoad.remove(old);
            this.readyToBakeQueue.remove(old);
            this.retries.remove(old);
            this.readRetries.remove(old);
            this.queuedBake.remove(old);
        }
        if (snapshot.empty()) {
            if (old != null) {
                this.sections.remove(key);
                removeFromSpatialIndex(key, old);
                old.revision++;
                closeMeshes(old);
                this.residentMeshes.remove(old);
            }
            this.deletedSections.add(key);
            return;
        }
        this.deletedSections.remove(key);
        boolean near = camera != null && distanceSq(snapshot, camera.x, camera.y, camera.z) <= maxDistanceSq;
        Entry entry = old;
        if (entry == null) {
            entry = new Entry(key, snapshot);
            this.sections.put(key, entry);
            addToSpatialIndex(key, entry);
            if (!this.candidatesDirty && near) {
                this.candidates.add(entry);
                this.nativeCandidates.offer(entry, snapshot.sx(), snapshot.sz());
            }
        } else {
            entry.revision++;
            entry.snapshot = snapshot;
            entry.bakeComplete = false;
            entry.readFailures = 0;
            entry.holders = snapshot.holders();
            entry.holdersScanned = entry.holders != null;
            if (snapshot.data() == null) entry.hasHash = false;
        }
        entry.saved = saved;
        if (saved && snapshot.data() != null && (!near || preloadFull())) entry.unloadData();
        if (near && !this.candidatesDirty) {
            if (entry.snapshot.data() != null) {
                this.queuedLoad.remove(entry);
                if (!this.baking.contains(key) && this.queuedBake.add(entry)) this.readyToBakeQueue.add(entry);
            } else if (entry.readFailures == 0 && !this.loading.contains(key)) {
                queueRead(entry);
            }
        }
    }

    private void startBaseline(WorldEngine engine) {
        this.storageLoaded = true;
        this.baseline = new KeyBaseline(engine, LittleTilesStore.TABLE);
    }

    private void drainBaseline(Vec3 camera, double radiusSq) {
        if (this.baseline == null) return;
        this.baseline.drain(BASELINE_CHUNKS_PER_TICK, key -> {
            if (this.sections.containsKey(key) || this.deletedSections.contains(key)) return;
            installSnapshot(marker(key), true, camera, radiusSq);
        });
        if (this.baseline.isFinished()) {
            if (this.baseline.completedSuccessfully() && this.boundEngine != null && this.boundEngine.littleTiles != null) {
                this.boundEngine.littleTiles.complete();
            }
            this.baseline.close();
            this.baseline = null;
        }
    }

    private void cancelBaseline() {
        if (this.baseline != null) this.baseline.close();
        this.baseline = null;
        this.storageLoaded = false;
    }

    private static double computeLoadPriority(LittleTilesCompat.SectionSnapshot s, double camX, double camZ,
                                              double distSq, double vanillaReach) {
        boolean inVanilla = Math.abs(s.sx() * 16.0 + 8.0 - camX) <= vanillaReach
                && Math.abs(s.sz() * 16.0 + 8.0 - camZ) <= vanillaReach;
        return inVanilla ? distSq + IN_VANILLA_PRIORITY_PENALTY : distSq;
    }

    private static double distanceSq(LittleTilesCompat.SectionSnapshot snapshot, double x, double y, double z) {
        return distanceSq(snapshot.sx(), snapshot.sy(), snapshot.sz(), x, y, z);
    }

    private static double distanceSq(int sx, int sy, int sz, double x, double y, double z) {
        double dx = sx * 16.0 + 8.0 - x;
        double dy = sy * 16.0 + 8.0 - y;
        double dz = sz * 16.0 + 8.0 - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** 仅扫描 RocksDB 键并按 256 个 key 分块流式交付，避免启动时拷贝/解码全部快照载荷。 */
    private static final class KeyBaseline implements AutoCloseable {
        private static final int CHUNK_SIZE = 256;
        private static final class Cancelled extends RuntimeException {
            Cancelled() { super(null, null, false, false); }
        }
        private static final Cancelled CANCELLED = new Cancelled();

        private final WorldEngine engine;
        private final String table;
        private final ConcurrentLinkedQueue<long[]> chunks = new ConcurrentLinkedQueue<>();
        private volatile boolean cancelled;
        private volatile boolean finished;
        private volatile boolean completed;
        private boolean started;

        KeyBaseline(WorldEngine engine, String table) {
            this.engine = engine;
            this.table = table;
        }

        private boolean usable() {
            return !this.cancelled && this.engine.isLive()
                    && (this.engine.instanceIn == null || this.engine.instanceIn.isRunning());
        }

        synchronized void start() {
            if (this.started || this.cancelled) return;
            if (!usable()) {
                this.finished = this.started = true;
                return;
            }
            this.started = true;
            this.engine.acquireRef();
            Thread thread = new Thread(this::read, "Voxy LittleTiles key reader");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            try {
                thread.start();
            } catch (RuntimeException | Error failure) {
                this.started = false;
                this.engine.releaseRef();
                throw failure;
            }
        }

        private void read() {
            boolean ok = false;
            try {
                if (!usable()) return;
                final class Batch implements LongConsumer {
                    long[] buf = new long[CHUNK_SIZE];
                    int count;
                    @Override
                    public void accept(long key) {
                        if (!usable()) throw CANCELLED;
                        if (engine.littleTiles != null && !engine.littleTiles.baseline(key)) return;
                        this.buf[this.count++] = key;
                        if (this.count == CHUNK_SIZE) {
                            chunks.add(this.buf);
                            this.buf = new long[CHUNK_SIZE];
                            this.count = 0;
                        }
                    }
                    void flush() {
                        if (this.count > 0 && usable()) chunks.add(Arrays.copyOf(this.buf, this.count));
                    }
                }
                var batch = new Batch();
                this.engine.storage.forEachAuxKey(this.table, batch);
                batch.flush();
                ok = true;
            } catch (Cancelled ignored) {
            } catch (Throwable failure) {
                if (usable()) Logger.error("Scanning LittleTiles aux keys", failure);
            } finally {
                try {
                    this.engine.releaseRef();
                } finally {
                    if (ok && !this.cancelled) this.completed = true;
                    this.finished = true;
                }
            }
        }

        void drain(int maxChunks, LongConsumer consumer) {
            start();
            int drained = 0;
            while (drained < maxChunks && usable()) {
                long[] chunk = this.chunks.poll();
                if (chunk == null) break;
                for (long key : chunk) consumer.accept(key);
                drained++;
            }
        }

        boolean isFinished() {
            return (this.finished || this.cancelled) && this.chunks.isEmpty();
        }

        boolean completedSuccessfully() {
            return this.completed && !this.cancelled && this.chunks.isEmpty();
        }

        @Override
        public void close() {
            this.cancelled = true;
            this.chunks.clear();
            this.finished = true;
        }
    }

    private record Update(LittleTilesCompat.SectionSnapshot snapshot, boolean saved) {}
    private record MaterialSample(int[] spriteIds, int[] spriteFlags, int baseTint, int tintedTint, int tintedFaces,
                                  int alpha, boolean translucent, boolean nonOccluding, int emission, int customId) {}
    private record CpuMeshes(DistantMeshBuilder.CpuMesh opaque, DistantMeshBuilder.CpuMesh translucent) {
        void free() {
            if (opaque != null) opaque.free();
            if (translucent != null) translucent.free();
        }
    }
    private enum ReadState { OK, CANCELLED, MISSING, CORRUPT, IO }
    private record LoadResult(Entry owner, int generation, int revision, LittleTilesCompat.SectionSnapshot loaded,
                              ReadState state) {}
    // 取消的任务只归还在途名额，空快照不会触发失败重试。
    private record BakeResult(long key, int generation, LittleTilesCompat.SectionSnapshot snapshot,
                              CpuMeshes mesh) {}

    private static LittleTilesCompat.SectionSnapshot marker(long key) {
        return new LittleTilesCompat.SectionSnapshot(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key),
                List.of(), null, null);
    }

    private static final class Entry {
        final long key;
        volatile int revision;
        LittleTilesCompat.SectionSnapshot snapshot;
        long[] holders;
        boolean holdersScanned;
        long hashA, hashB;
        boolean hasHash;
        double loadPriority;
        int readFailures;
        DistantMesh opaqueMesh;
        DistantMesh translucentMesh;
        long bucket;
        boolean saved;
        boolean bakeComplete;
        long retryAfterNanos;

        Entry(long key, LittleTilesCompat.SectionSnapshot snapshot) {
            this.key = key;
            this.snapshot = snapshot;
            if (snapshot.holders() != null) {
                this.holders = snapshot.holders();
                this.holdersScanned = true;
            }
            if (snapshot.data() != null) recordHash(snapshot);
        }

        boolean recordHash(LittleTilesCompat.SectionSnapshot s) {
            var materials = s.materials();
            long a = mix64(0x9E3779B97F4A7C15L ^ materials.size());
            long b = mix64(0xD1B54A32D192ED03L ^ (materials.size() * 31L));
            for (int i = 0; i < materials.size(); i++) {
                var m = materials.get(i);
                int id = Block.getId(m.state());
                a = mix64(a ^ ((long) id << 32 | m.color() & 0xFFFFFFFFL));
                b = mix64(b * 0x9E3779B97F4A7C15L + (((long) m.color() << 32) ^ id));
            }
            var data = s.data();
            a = mix64(a ^ data.groups().length);
            for (int group : data.groups()) {
                a = mix64(a ^ group);
                b = mix64(b * 31L + group);
            }
            a = mix64(a ^ data.boxes().length);
            for (long box : data.boxes()) {
                a = mix64(a ^ box);
                b = mix64(b * 131L + box);
            }
            boolean same = hasHash && hashA == a && hashB == b;
            hashA = a;
            hashB = b;
            hasHash = true;
            return same;
        }

        boolean matchesContent(LittleTilesCompat.SectionSnapshot other) {
            if (snapshot.data() == null) return recordHash(other) && readFailures == 0;
            if (snapshot.sameContent(other)) return true;
            recordHash(other);
            return false;
        }

        /** 烘焙上传后仅释放快照体素载荷，保留 holders 与内容哈希用于原生深度保护和去重。 */
        void unloadData() {
            this.snapshot = marker(this.key);
        }

        /** 远处驱逐时连同 holders 一并释放，重新进入候选后按需恢复。 */
        void unloadFar() {
            this.snapshot = marker(this.key);
            this.holders = null;
            this.holdersScanned = false;
            this.readFailures = 0;
        }

        boolean canRead() {
            // 已到期的重试可能尚在优先队列，刷新候选时要保留。
            return readFailures == 0 || readFailures > 0 && readFailures <= 3 && System.nanoTime() - retryAfterNanos >= 0;
        }

        boolean hasMesh() { return opaqueMesh != null || translucentMesh != null; }
    }
}
