package me.cortex.voxy.client.compat.littletiles;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.client.compat.MeshUploadBudget;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.compat.AuxiliaryTableLoader;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.TreeSet;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.lwjgl.opengl.GL11C.GL_ALWAYS;
import static org.lwjgl.opengl.GL11C.GL_BLEND;
import static org.lwjgl.opengl.GL11C.GL_CULL_FACE;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_EQUAL;
import static org.lwjgl.opengl.GL11C.GL_KEEP;
import static org.lwjgl.opengl.GL11C.GL_REPLACE;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.glDepthFunc;
import static org.lwjgl.opengl.GL11C.glDepthMask;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL11C.glStencilFunc;
import static org.lwjgl.opengl.GL11C.glStencilOp;
import static org.lwjgl.opengl.GL14C.glBlendFuncSeparate;
import static org.lwjgl.opengl.GL11C.GL_ONE;
import static org.lwjgl.opengl.GL11C.GL_ONE_MINUS_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_SRC_ALPHA;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

/** LittleTiles 微方块快照的索引、异步烘焙和远景绘制。 */
public final class LittleTilesDistantRenderer implements LodPipelineHooks.Renderer, LodPipelineHooks.TranslucentRenderer {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int BUCKET_SHIFT = 3;
    private static final int BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int MAX_BAKES_IN_FLIGHT = 2;
    private static final int MAX_BAKE_CHECKS_PER_TICK = 32;
    private static final double CANDIDATE_PADDING = 58.0;
    private static volatile LittleTilesDistantRenderer active;

    private final ConcurrentLinkedQueue<Update> updates = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BakeResult> completedBakes = new ConcurrentLinkedQueue<>();
    private final MeshUploadBudget<BakeResult> uploads = new MeshUploadBudget<>(
            completedBakes, this::prepareUpload, this::upload, this::schedulePending);
    private volatile int worldGeneration;
    private boolean bakingEnabled;
    private double uploadRadiusSq;
    private final Long2ObjectOpenHashMap<Entry> sections = new Long2ObjectOpenHashMap<>();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet deletedSections = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final Long2ObjectOpenHashMap<LongLinkedOpenHashSet> spatialBuckets = new Long2ObjectOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<Entry> candidates = new ReferenceLinkedOpenHashSet<>();
    private final NativeDepthProtection.Candidates<Entry> nativeCandidates = new NativeDepthProtection.Candidates<>();
    private final HashSet<Entry> residentMeshes = new HashSet<>();
    private final ReferenceLinkedOpenHashSet<Entry> bakeQueue = new ReferenceLinkedOpenHashSet<>();
    private final TreeSet<Entry> retries = new TreeSet<>(Comparator.<Entry>comparingLong(e -> e.retryAfterNanos)
            .thenComparingLong(e -> LittleTilesStore.key(e.snapshot.sx(), e.snapshot.sy(), e.snapshot.sz())));
    private final HashSet<Entry> queued = new HashSet<>();
    private final LongLinkedOpenHashSet baking = new LongLinkedOpenHashSet();
    private final ExecutorService bakeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Voxy LittleTiles baker");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private SectionStorage storage;
    private AuxiliaryTableLoader<LittleTilesCompat.SectionSnapshot> baseline;
    private me.cortex.voxy.common.world.WorldEngine boundEngine;
    private ClientLevel level;
    private boolean storageLoaded;
    private int lastBucketX = Integer.MIN_VALUE, lastBucketZ = Integer.MIN_VALUE;
    private int lastRefreshX = Integer.MIN_VALUE, lastRefreshY = Integer.MIN_VALUE, lastRefreshZ = Integer.MIN_VALUE;
    private boolean pressure;
    private volatile net.minecraft.world.phys.Vec3 candidateCenter;
    private double lastCandidateDistance = -1;
    private int lastCandidateRadius = -1;
    private boolean candidatesDirty = true;

    public LittleTilesDistantRenderer() {
        active = this;
    }

    public static void accept(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot, boolean saved) {
        LittleTilesDistantRenderer renderer = active;
        if (renderer != null) {
            synchronized (renderer.updates) {
                renderer.updates.add(new Update(storage, snapshot, saved));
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
        if (enabled && !sections.isEmpty()) {
            refreshCandidates(camera, maxDistance, prefetchDistanceSq);
            // 局部更新和在途任务沿用候选集中心，避免相机折返时漏掉边缘区段。
            camera = candidateCenter;
        } else {
            candidatesDirty = true;
        }
        if (!enabled) camera = null;
        drainBaseline(256 - drainUpdates(this.baseline == null ? 256 : 192, camera, prefetchDistanceSq), camera, prefetchDistanceSq);
        if (!enabled) {
            pauseBakes();
            return;
        }
        bakingEnabled = true;
        uploadRadiusSq = prefetchDistanceSq;
        if (completedBakes.isEmpty()) schedulePending();
        else uploads.ready();
    }

    private void schedulePending() {
        if (bakeQueue.isEmpty() && retries.isEmpty()) return;
        var center = candidateCenter;
        scheduleBakes(center.x, center.y, center.z, uploadRadiusSq);
    }

    private void bindStorage(me.cortex.voxy.common.world.WorldEngine engine, ClientLevel level) {
        synchronized (this.updates) {
            cancelBaseline();
            boolean sameLevel = this.level == level;
            var previous = sameLevel && this.boundEngine.isLive() ? this.boundEngine : null;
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
            var incoming = new ArrayList<Update>();
            // 旧存储可能已关闭；只迁移内存快照，空快照也要保留以免删除的模型复活。
            Update update;
            while ((update = this.updates.poll()) != null) {
                if (update.storage == engine.storage) incoming.add(update);
                else if (sameLevel && update.storage == this.storage) {
                    var snapshot = update.snapshot;
                    carried.put(LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz()), snapshot);
                }
            }
            clearMeshes();
            this.level = level;
            this.storage = engine.storage;
            this.boundEngine = engine;
            startBaseline(engine);
            for (var pending : incoming) {
                var snap = pending.snapshot;
                carried.remove(LittleTilesStore.key(snap.sx(), snap.sy(), snap.sz()));
            }
            carried.long2ObjectEntrySet().removeIf(e -> !engine.littleTiles.reserveMigration(e.getLongKey(), e.getValue()));
            if (!carried.isEmpty()) {
                engine.acquireRef();
                if (previous != null) previous.acquireRef();
                bakeExecutor.execute(() -> {
                    try {
                        for (var entry : carried.long2ObjectEntrySet()) {
                            var token = entry.getValue();
                            var snapshot = token.data() != null ? token : LittleTilesStore.load(previous.storage,
                                    token.sx(), token.sy(), token.sz());
                            engine.littleTiles.migrate(entry.getLongKey(), token, snapshot);
                        }
                    } finally {
                        if (previous != null) previous.releaseRef();
                        engine.releaseRef();
                    }
                });
            }
            for (var pending : incoming) {
                this.baseline.markUpdated(LittleTilesStore.key(pending.snapshot.sx(), pending.snapshot.sy(), pending.snapshot.sz()));
                this.updates.add(pending);
            }
        }
    }

    @Override
    public void onResourceReload() {
        visuals.clear();
        // 旧异步结果沿用现有代次门禁丢弃，仍占额度直到实际完成。
        this.worldGeneration++;
        this.bakeQueue.clear();
        this.queued.clear();
        this.retries.clear();
        for (Entry entry : residentMeshes) entry.closeMeshes();
        this.residentMeshes.clear();
        this.candidatesDirty = true;
        discardCompletedBakes();
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        checkpoint();
        clearMeshes();
        this.storage = null;
        this.boundEngine = null;
        this.level = null;
        this.storageLoaded = false;
        this.updates.clear();
    }

    // ---- 绘制 ----------------------------------------------------------

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantLittleTiles || level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (s.holders() != null && batch.section(s.sx(), s.sy(), s.sz())) batch.holders(s.holders());
        }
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
        if (this.residentMeshes.isEmpty() || this.candidates.isEmpty() || !VoxyConfig.CONFIG.isRenderingEnabled()
                || !VoxyConfig.CONFIG.distantLittleTiles) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;

        double handoffDistanceSq = me.cortex.voxy.client.compat.SectionHandoff.distanceSquared();
        double maxDistance = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantLittleTilesMaxChunks);
        double maxDistanceSq = maxDistance * maxDistance;
        boolean bound = false;
        boolean curved = false;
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
                double farX = Math.abs(dx) + 8.0, farZ = Math.abs(dz) + 8.0;
                double handoffSq = farX * farX + farZ * farZ;
                if (handoffSq < handoffDistanceSq && me.cortex.voxy.client.compat.SectionHandoff.vanillaOwns(
                        source.sx(), source.sy(), source.sz())) continue;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!bound) {
                    if (translucent) pipeline.setupAndBindTranslucent(viewport);
                    else pipeline.setupAndBindOpaque(viewport);
                    (translucent ? DistantShaders.forTranslucentPipeline(pipeline)
                            : DistantShaders.forPipeline(pipeline, false)).bind();
                    DistantShaders.bindTextures();
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(depthFunc);
                    glDepthMask(!translucent);
                    if (translucent) {
                        glDisable(GL_CULL_FACE);
                        glEnable(GL_BLEND);
                        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                    } else {
                        glEnable(GL_CULL_FACE);
                        glDisable(GL_BLEND);
                    }
                    glEnable(GL_STENCIL_TEST);
                    glStencilFunc(GL_ALWAYS, 3, 0xFF);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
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
        }
    }

    // ---- CPU 烘焙与材质采样 -------------------------------------------

    private TileMesher mesher;

    private CpuMeshes bake(LittleTilesCompat.SectionSnapshot snapshot, MaterialSample[] materials) {
        boolean[] transparent = new boolean[materials.length];
        for (int i = 0; i < materials.length; i++) transparent[i] = materials[i].translucent;
        if (mesher == null) mesher = new TileMesher();
        var out = new Output(materials);
        try {
            mesher.load(snapshot.data(), transparent);
            mesher.emit(out);
            var opaque = out.opaque == null ? null : out.opaque.assemble();
            try {
                if (opaque != null && opaque.quadCount >= 12) bakeLevels(out, opaque);
                return new CpuMeshes(opaque, out.transparent == null ? null : out.transparent.assemble());
            } catch (Throwable failure) {
                if (opaque != null) opaque.free();
                throw failure;
            }
        } catch (Throwable failure) {
            // 输出中断后，切片可能仍有尚未消费的面。
            mesher = null;
            throw failure;
        } finally {
            if (mesher != null) mesher.release();
            if (out.opaque != null) out.opaque.discard();
            if (out.transparent != null) out.transparent.discard();
        }
    }

    private void bakeLevels(Output out, DistantMeshBuilder.CpuMesh base) {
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
        if (count > 0) base.setVoxelLevels(java.util.Arrays.copyOf(grids, count), java.util.Arrays.copyOf(levels, count));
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
                builder.rawVertex(x, y, z, m.u[side], m.v[side], light >>> 4, Math.max(light & 15, m.emission),
                        SHADE[side], side, m.tint, m.alpha, m.customId);
            }
        }
    }

    private static int multiply(int a, int b) {
        return (((((a >> 16) & 255) * ((b >> 16) & 255) / 255) & 255) << 16)
                | (((((a >> 8) & 255) * ((b >> 8) & 255) / 255) & 255) << 8)
                | (((a & 255) * (b & 255) / 255) & 255);
    }

    private record Visual(float[] u, float[] v, boolean translucent) {}
    private final java.util.IdentityHashMap<BlockState, Visual> visuals = new java.util.IdentityHashMap<>();

    private static Visual visual(BlockState state) {
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        var data = ModelData.EMPTY;
        float[] u = new float[6], v = new float[6];
        var random = RandomSource.create(42);
        var layers = model.getRenderTypes(state, random, data);
        boolean translucent = false;
        for (var layer : layers) if (layer == RenderType.translucent()) translucent = true;
        for (Direction direction : DIRECTIONS) {
            TextureAtlasSprite sprite = null;
            for (int pass = 0; pass < 2 && sprite == null; pass++) {
                for (var layer : layers) {
                    random.setSeed(42);
                    var quads = model.getQuads(state, pass == 0 ? direction : null, random, data, layer);
                    for (var quad : quads) {
                        if (pass == 0 || quad.getDirection() == direction) {
                            sprite = quad.getSprite();
                            break;
                        }
                    }
                    if (sprite != null) break;
                }
            }
            if (sprite == null) sprite = model.getParticleIcon(data);
            int face = direction.get3DDataValue();
            u[face] = (sprite.getU0() + sprite.getU1()) * 0.5f;
            v[face] = (sprite.getV0() + sprite.getV1()) * 0.5f;
        }
        return new Visual(u, v, translucent);
    }

    private MaterialSample[] prepareMaterials(LittleTilesCompat.SectionSnapshot snapshot) {
        var mc = Minecraft.getInstance();
        var samples = new MaterialSample[snapshot.materials().size()];
        var pos = new BlockPos(snapshot.sx() * 16 + 8, snapshot.sy() * 16 + 8, snapshot.sz() * 16 + 8);
        for (int i = 0; i < samples.length; i++) {
            BlockState state = snapshot.materials().get(i).state();
            var visual = visuals.computeIfAbsent(state, LittleTilesDistantRenderer::visual);
            int color = snapshot.materials().get(i).color();
            int alpha = (color >>> 24) & 0xFF;
            int tint = color & 0xFFFFFF;
            int blockTint = mc.getBlockColors().getColor(state, mc.level, pos, 0);
            if (blockTint != -1) tint = multiply(tint, blockTint);
            samples[i] = new MaterialSample(visual.u, visual.v, tint, alpha, visual.translucent || alpha < 255,
                    Math.clamp(state.getLightEmission(mc.level, pos), 0, 15), shaderMaterialId(state));
        }
        return samples;
    }

    private static int shaderMaterialId(BlockState state) {
        try {
            if (!IrisUtil.IRIS_INSTALLED) return 0;
            var ids = net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.getBlockStateIds();
            return ids != null && ids.containsKey(state) ? ids.getInt(state) : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // ---- 候选索引、异步队列与资源回收 -------------------------------

    private void refreshCandidates(net.minecraft.world.phys.Vec3 center, double maxDistance, double maxDistanceSq) {
        double cameraX = center.x, cameraY = center.y, cameraZ = center.z;
        int bucketX = Math.floorDiv((int) Math.floor(cameraX), BUCKET_BLOCKS);
        int bucketZ = Math.floorDiv((int) Math.floor(cameraZ), BUCKET_BLOCKS);
        int refreshX = (int) Math.floor(cameraX);
        int refreshY = (int) Math.floor(cameraY);
        int refreshZ = (int) Math.floor(cameraZ);
        int radius = Math.max(1, (int) Math.ceil((maxDistance + CANDIDATE_PADDING) / BUCKET_BLOCKS) + 1);
        boolean tight = DistantMesh.memoryPressure();
        if (tight == pressure && !this.candidatesDirty && !nativeCandidates.needsRefresh() && bucketX == this.lastBucketX && bucketZ == this.lastBucketZ
                && maxDistance == this.lastCandidateDistance && Math.abs(refreshY - this.lastRefreshY) < 32
                && radius == this.lastCandidateRadius && Math.abs(refreshX - this.lastRefreshX) < 32
                && Math.abs(refreshZ - this.lastRefreshZ) < 32) return;

        pressure = tight;
        candidateCenter = center;
        nativeCandidates.reset(cameraX, cameraZ, 32);
        for (Entry entry : candidates) {
            if (entry.saved && !entry.hasMesh() && entry.snapshot.data() != null
                    && distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) entry.unload();
        }
        this.candidates.clear();
        // 候选覆盖下一次刷新前的三轴位移，精确距离仍在绘制时裁剪。
        NearbyBuckets.forEach(this.spatialBuckets, bucketX, bucketZ, radius, keys -> {
            for (var it = keys.iterator(); it.hasNext();) {
                long key = it.nextLong();
                Entry entry = this.sections.get(key);
                if (entry == null || distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) continue;
                this.candidates.add(entry);
                nativeCandidates.offer(entry, entry.snapshot.sx(), entry.snapshot.sz());
                if (!entry.bakeComplete && !this.baking.contains(key) && this.queued.add(entry)) this.bakeQueue.add(entry);
            }
        });

        double farSq = tight ? maxDistanceSq : (maxDistance + BUCKET_BLOCKS * 2.0) * (maxDistance + BUCKET_BLOCKS * 2.0);
        // resident 独立于可见候选，缓慢穿过保留带后仍能回收。
        for (var iterator = this.residentMeshes.iterator(); iterator.hasNext();) {
            Entry entry = iterator.next();
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > farSq) {
                entry.closeMeshes();
                if (entry.saved) entry.unload();
                iterator.remove();
            }
        }
        this.lastBucketX = bucketX;
        this.lastBucketZ = bucketZ;
        this.lastRefreshX = refreshX;
        this.lastRefreshY = refreshY;
        this.lastRefreshZ = refreshZ;
        this.lastCandidateRadius = radius;
        this.lastCandidateDistance = maxDistance;
        this.candidatesDirty = false;
    }

    private void scheduleBakes(double cameraX, double cameraY, double cameraZ, double maxDistanceSq) {
        int remaining = MAX_BAKE_CHECKS_PER_TICK;
        long now = System.nanoTime();
        while (remaining > 0 && !this.retries.isEmpty() && now - this.retries.first().retryAfterNanos >= 0) {
            this.bakeQueue.add(this.retries.pollFirst());
            remaining--;
        }
        while (remaining-- > 0 && this.baking.size() < MAX_BAKES_IN_FLIGHT && !this.bakeQueue.isEmpty()) {
            Entry entry = this.bakeQueue.removeFirst();
            this.queued.remove(entry);
            long key = LittleTilesStore.key(entry.snapshot.sx(), entry.snapshot.sy(), entry.snapshot.sz());
            if (this.sections.get(key) != entry || entry.bakeComplete || this.baking.contains(key)) continue;
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) continue;
            MaterialSample[] materials;
            try {
                materials = entry.snapshot.data() == null ? null : prepareMaterials(entry.snapshot);
            } catch (Throwable t) {
                Logger.error("Preparing LittleTiles LOD materials", t);
                retryBake(key, entry);
                continue;
            }
            int generation = this.worldGeneration;
            var snapshot = entry.snapshot;
            int revision = entry.revision;
            var engine = boundEngine;
            if (materials == null) engine.acquireRef();
            baking.add(key);
            try {
                bakeExecutor.execute(() -> {
                    CpuMeshes mesh = null;
                    LittleTilesCompat.SectionSnapshot loaded = null;
                    var center = candidateCenter;
                    boolean valid = generation == worldGeneration && revision == entry.revision
                            && distanceSq(snapshot, center.x, center.y, center.z) <= maxDistanceSq;
                    try {
                        if (valid && materials == null) {
                            loaded = LittleTilesStore.load(engine.storage, snapshot.sx(), snapshot.sy(), snapshot.sz());
                        } else if (valid) {
                            mesh = bake(snapshot, materials);
                        }
                    } catch (Throwable failure) {
                        Logger.error("Baking LittleTiles LOD mesh", failure);
                    } finally {
                        if (materials == null) engine.releaseRef();
                    }
                    // 与清队列互斥，迟到结果只归还在途名额。
                    synchronized (completedBakes) {
                        if (generation != worldGeneration || revision != entry.revision) {
                            if (mesh != null) mesh.free();
                            completedBakes.add(new BakeResult(key, generation, null, null, null));
                        } else {
                            completedBakes.add(new BakeResult(key, generation, valid ? snapshot : null, mesh, loaded));
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                if (materials == null) engine.releaseRef();
                baking.remove(key);
                retryBake(key, entry);
                Logger.error("Scheduling LittleTiles LOD bake", e);
            }
        }
    }

    private long prepareUpload(BakeResult r) {
        Entry entry = sections.get(r.key);
        var mc = Minecraft.getInstance();
        var center = mc.gameRenderer.getMainCamera().getPosition();
        boolean nearby = entry != null && mc.level == level && VoxyConfig.CONFIG.isRenderingEnabled()
                && VoxyConfig.CONFIG.distantLittleTiles && distanceSq(entry.snapshot, center.x, center.y, center.z) <= uploadRadiusSq;
        if (!nearby || r.generation != worldGeneration || entry.snapshot != r.snapshot) {
            baking.remove(r.key);
            if (r.mesh != null) r.mesh.free();
            if (nearby && !entry.bakeComplete && queued.add(entry)) bakeQueue.add(entry);
            return -1;
        }
        if (r.loaded != null) {
            baking.remove(r.key);
            entry.snapshot = r.loaded;
            if (queued.add(entry)) bakeQueue.add(entry);
            return -1;
        }
        if (r.mesh == null) {
            baking.remove(r.key);
            // 缺失或损坏的缓存等下一份实时快照，避免每秒反复解码。
            if (r.snapshot.data() == null) entry.bakeComplete = true;
            else retryBake(r.key, entry);
            return -1;
        }
        return (r.mesh.opaque == null ? 0L : r.mesh.opaque.byteSize())
                + (r.mesh.translucent == null ? 0L : r.mesh.translucent.byteSize());
    }

    private void upload(BakeResult result) {
        baking.remove(result.key);
        Entry entry = sections.get(result.key);
        DistantMesh opaque = null, translucent = null;
        try {
            try {
                opaque = DistantMeshBuilder.uploadStatic(result.mesh.opaque);
            } catch (Throwable failure) {
                if (result.mesh.translucent != null) result.mesh.translucent.free();
                throw failure;
            }
            translucent = DistantMeshBuilder.upload(result.mesh.translucent);
            entry.closeMeshes();
            entry.opaqueMesh = opaque;
            entry.translucentMesh = translucent;
            entry.bakeComplete = true;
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
        if (bakingEnabled) {
            bakingEnabled = false;
            worldGeneration++;
            candidatesDirty = true;
            bakeQueue.clear();
            retries.clear();
            queued.clear();
        }
        discardCompletedBakes();
    }

    private void discardCompletedBakes() {
        uploads.reset();
        synchronized (completedBakes) {
            BakeResult result;
            while ((result = completedBakes.poll()) != null) {
                baking.remove(result.key);
                if (result.mesh != null) result.mesh.free();
                candidatesDirty = true;
            }
        }
    }

    private void retryBake(long key, Entry entry) {
        if (this.sections.get(key) == entry && this.queued.add(entry)) {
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
        if (this.candidates.remove(entry)) nativeCandidates.remove(entry);
    }

    private static long bucketKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private void clearMeshes() {
        visuals.clear();
        for (var entry : residentMeshes) entry.closeMeshes();
        this.residentMeshes.clear();
        this.sections.clear();
        this.deletedSections.clear();
        this.spatialBuckets.clear();
        nativeCandidates.clear();
        this.candidates.clear();
        this.bakeQueue.clear();
        this.retries.clear();
        this.queued.clear();
        this.worldGeneration++;
        this.lastBucketX = this.lastBucketZ = Integer.MIN_VALUE;
        this.lastRefreshX = this.lastRefreshY = this.lastRefreshZ = Integer.MIN_VALUE;
        this.lastCandidateDistance = -1;
        this.lastCandidateRadius = -1;
        this.candidatesDirty = true;
        discardCompletedBakes();
    }

    private void checkpoint() {
        cancelBaseline();
        if (boundEngine == null || !boundEngine.isLive()) return;
        drainUpdates(Integer.MAX_VALUE, null, 0.0);
    }

    private int drainUpdates(int limit, Vec3 camera, double maxDistanceSq) {
        Update update;
        int applied = 0;
        while (applied < limit && (update = this.updates.poll()) != null) {
            applied++;
            if (update.storage != this.storage) continue;
            var snapshot = update.snapshot;
            long key = LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
            if (this.baseline != null) this.baseline.markUpdated(key);
            installSnapshot(snapshot, update.saved, camera, maxDistanceSq);
        }
        return applied;
    }

    private void installSnapshot(LittleTilesCompat.SectionSnapshot snapshot, boolean saved, Vec3 camera, double maxDistanceSq) {
        long key = LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz());

        Entry old = this.sections.get(key);
        if (old != null && old.snapshot.sameContent(snapshot)) {
            old.saved |= saved;
            return;
        }
        if (old != null) {
            this.bakeQueue.remove(old);
            this.retries.remove(old);
            this.queued.remove(old);
        }
        if (snapshot.empty()) {
            if (old != null) {
                this.sections.remove(key);
                removeFromSpatialIndex(key, old);
                old.revision++;
                old.closeMeshes();
                this.residentMeshes.remove(old);
            }
            this.deletedSections.add(key);
            return;
        }
        this.deletedSections.remove(key);
        boolean near = camera != null && distanceSq(snapshot, camera.x(), camera.y(), camera.z()) <= maxDistanceSq;
        Entry entry = old;
        if (entry == null) {
            entry = new Entry(snapshot);
            this.sections.put(key, entry);
            addToSpatialIndex(key, entry);
            if (!candidatesDirty && near) {
                candidates.add(entry);
                nativeCandidates.offer(entry, snapshot.sx(), snapshot.sz());
            }
        } else {
            entry.revision++;
            entry.snapshot = snapshot;
            entry.bakeComplete = false;
        }
        entry.saved = saved;
        if (saved && !near && !entry.hasMesh() && snapshot.data() != null) entry.unload();
        if (near && !candidatesDirty && !this.baking.contains(key) && this.queued.add(entry)) this.bakeQueue.add(entry);
    }

    private void startBaseline(me.cortex.voxy.common.world.WorldEngine engine) {
        this.storageLoaded = true;
        this.baseline = new AuxiliaryTableLoader<>(engine, LittleTilesStore.TABLE, (key, value) -> {
            if (!engine.littleTiles.baseline(key)) return null;
            return marker(key);
        }, snapshot -> 64L);
        for (long key : this.sections.keySet()) this.baseline.markUpdated(key);
        for (long key : this.deletedSections) this.baseline.markUpdated(key);
    }

    private void drainBaseline(int limit, Vec3 camera, double maxDistanceSq) {
        if (this.baseline == null) return;
        this.baseline.drain(limit, (key, snapshot) -> installSnapshot(snapshot, true, camera, maxDistanceSq));
        if (this.baseline.isFinished()) {
            this.boundEngine.littleTiles.complete();
            this.baseline.close();
            this.baseline = null;
        }
    }

    private void cancelBaseline() {
        if (this.baseline != null) this.baseline.close();
        this.baseline = null;
        this.storageLoaded = false;
    }

    private static double distanceSq(LittleTilesCompat.SectionSnapshot snapshot, double x, double y, double z) {
        double dx = snapshot.sx() * 16.0 + 8.0 - x;
        double dy = snapshot.sy() * 16.0 + 8.0 - y;
        double dz = snapshot.sz() * 16.0 + 8.0 - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private record Update(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot, boolean saved) {}
    private record MaterialSample(float[] u, float[] v, int tint, int alpha, boolean translucent,
                                  int emission, int customId) {}
    private record CpuMeshes(DistantMeshBuilder.CpuMesh opaque, DistantMeshBuilder.CpuMesh translucent) {
        void free() {
            if (opaque != null) opaque.free();
            if (translucent != null) translucent.free();
        }
    }
    // 取消的任务只归还在途名额，空快照不会触发失败重试。
    private record BakeResult(long key, int generation, LittleTilesCompat.SectionSnapshot snapshot,
                              CpuMeshes mesh, LittleTilesCompat.SectionSnapshot loaded) {}
    private static LittleTilesCompat.SectionSnapshot marker(long key) {
        return new LittleTilesCompat.SectionSnapshot(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key),
                java.util.List.of(), null, null);
    }

    private static final class Entry {
        volatile int revision;
        LittleTilesCompat.SectionSnapshot snapshot;
        DistantMesh opaqueMesh;
        DistantMesh translucentMesh;
        long bucket;
        boolean saved;
        boolean bakeComplete;
        long retryAfterNanos;
        Entry(LittleTilesCompat.SectionSnapshot snapshot) { this.snapshot = snapshot; }
        void unload() {
            snapshot = marker(LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz()));
        }
        boolean hasMesh() { return opaqueMesh != null || translucentMesh != null; }
        void closeMeshes() {
            if (opaqueMesh != null) opaqueMesh.free();
            if (translucentMesh != null) translucentMesh.free();
            opaqueMesh = null;
            translucentMesh = null;
            bakeComplete = false;
        }
    }
}
