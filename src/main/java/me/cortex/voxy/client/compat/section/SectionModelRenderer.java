package me.cortex.voxy.client.compat.section;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.client.compat.MeshUploadBudget;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.compat.AuxiliaryTableLoader;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantVisibility;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.api.SectionModelProvider.Material;
import me.cortex.voxy.commonImpl.compat.section.ModelSection;
import me.cortex.voxy.commonImpl.compat.section.ModelStorage;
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

import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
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

/** 扩展模型快照的索引、异步烘焙和远景绘制。 */
public final class SectionModelRenderer implements LodPipelineHooks.Renderer, LodPipelineHooks.TranslucentRenderer {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int BUCKET_SHIFT = 3;
    private static final int BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int MAX_BAKES_IN_FLIGHT = 12;
    private static final int MAX_SHELLS_IN_FLIGHT = 24;
    private static final int MAX_BAKE_CHECKS_PER_TICK = 32;
    private static final double CANDIDATE_PADDING = 58.0;
    private final ModelStorage models;

    private final ConcurrentLinkedQueue<Update> updates = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BakeResult> completedBakes = new ConcurrentLinkedQueue<>();
    private final MeshUploadBudget<BakeResult> uploads = new MeshUploadBudget<>(
            completedBakes, this::prepareUpload, this::upload, this::schedulePending, 12);
    private final ConcurrentLinkedQueue<BakeResult> completedShells = new ConcurrentLinkedQueue<>();
    private final MeshUploadBudget<BakeResult> shellUploads = new MeshUploadBudget<>(
            completedShells, this::prepareUpload, this::upload, this::scheduleShells, 24);
    private volatile int worldGeneration;
    private boolean bakingEnabled;
    private double uploadRadiusSq;
    private int detailDistance;
    private final HashSet<Entry> zoomed = new HashSet<>();
    private long tickId, sampledTick = -1;
    private double zoomRadiusSq;
    private double vanillaInteriorSq;
    private final Long2ObjectOpenHashMap<Entry> sections = new Long2ObjectOpenHashMap<>();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet deletedSections = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final Long2ObjectOpenHashMap<LongLinkedOpenHashSet> spatialBuckets = new Long2ObjectOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<Entry> candidates = new ReferenceLinkedOpenHashSet<>();
    private final NativeDepthProtection.Candidates<Entry> nativeCandidates = new NativeDepthProtection.Candidates<>();
    private final Long2ObjectOpenHashMap<HashSet<Entry>> dependents = new Long2ObjectOpenHashMap<>();
    private final HashSet<Entry> residentMeshes = new HashSet<>();
    private static final Comparator<Entry> ORDER = Comparator.comparingDouble((Entry e) -> e.priority)
            .thenComparingLong(e -> e.key);
    private final TreeSet<Entry> bakeQueue = new TreeSet<>(ORDER);
    private final TreeSet<Entry> shellQueue = new TreeSet<>(ORDER);
    private final LongLinkedOpenHashSet shellBaking = new LongLinkedOpenHashSet();
    private SectionOrder order;
    private final TreeSet<Entry> retries = new TreeSet<>(Comparator.<Entry>comparingLong(e -> e.retryAfterNanos)
            .thenComparingLong(e -> ModelStorage.key(e.snapshot.sx(), e.snapshot.sy(), e.snapshot.sz())));
    private final HashSet<Entry> queued = new HashSet<>();
    private final LongLinkedOpenHashSet baking = new LongLinkedOpenHashSet();
    private final ExecutorService shellExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Voxy section coarse baker");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final ExecutorService bakeExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread thread = new Thread(r, "Voxy section model baker");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private SectionStorage storage;
    private AuxiliaryTableLoader<ModelSection> baseline;
    private Vec3 baselineCenter;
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

    public SectionModelRenderer(ModelStorage models) {
        this.models = models;
    }

    public void accept(SectionStorage storage, ModelSection snapshot) {
        synchronized (updates) {
            updates.add(new Update(storage, snapshot, false));
        }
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
        if (this.storage != engine.storage || this.level != mc.level) {
            bindStorage(engine, mc.level);
        }
        if (!this.storageLoaded) {
            startBaseline(engine);
        }

        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double maxDistance = VoxyConfig.CONFIG.createLodRadius();
        double prefetchDistanceSq = (maxDistance + CANDIDATE_PADDING) * (maxDistance + CANDIDATE_PADDING);
        boolean enabled = VoxyConfig.CONFIG.isRenderingEnabled();
        tickId++;
        int limit = models.detailDistance();
        double interior = Math.max(0, mc.options.getEffectiveRenderDistance() * 16.0 - 32.0);
        if (detailDistance != limit || vanillaInteriorSq != interior * interior) candidatesDirty = true;
        detailDistance = limit;
        vanillaInteriorSq = interior * interior;
        if (enabled) {
            refreshCandidates(camera, maxDistance, prefetchDistanceSq);
            // 局部更新和在途任务沿用候选集中心，避免相机折返时漏掉边缘区段。
            camera = candidateCenter;
        } else {
            candidatesDirty = true;
        }
        drainBaseline(256 - drainUpdates(this.baseline == null ? 256 : 192, camera, prefetchDistanceSq), camera, prefetchDistanceSq);
        if (!enabled) {
            pauseBakes();
            return;
        }
        expireZoom();
        bakingEnabled = true;
        uploadRadiusSq = prefetchDistanceSq;
        // The two lanes never bake the same section concurrently.
        if (!completedBakes.isEmpty() || !bakeQueue.isEmpty() || !retries.isEmpty()) uploads.ready();
        if (!completedShells.isEmpty() || !shellQueue.isEmpty()) shellUploads.ready();
    }

    private void schedulePending() {
        if (bakeQueue.isEmpty() && retries.isEmpty()) return;
        var center = candidateCenter;
        if (center == null) return;
        scheduleBakes();
    }

    private void scheduleShells() {
        scheduleLane(shellQueue, shellBaking, MAX_SHELLS_IN_FLIGHT, true);
    }

    private void bindStorage(me.cortex.voxy.common.world.WorldEngine engine, ClientLevel level) {
        synchronized (this.updates) {
            cancelBaseline();
            boolean sameLevel = this.level == level;
            var carried = new HashMap<Long, ModelSection>();
            if (sameLevel) {
                for (var entry : this.sections.long2ObjectEntrySet()) {
                    carried.put(entry.getLongKey(), entry.getValue().snapshot);
                }
                // 已消费的删除也要迁移，不能让新存储的旧快照复活。
                for (long key : this.deletedSections) {
                    carried.put(key, ModelSection.of(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key),
                            java.util.List.of()));
                }
            }
            var incoming = new ArrayList<Update>();
            // 旧存储可能已关闭；只迁移内存快照，空快照也要保留以免删除的模型复活。
            Update update;
            while ((update = this.updates.poll()) != null) {
                if (update.storage == engine.storage) incoming.add(update);
                else if (sameLevel && update.storage == this.storage) {
                    var snapshot = update.snapshot;
                    carried.put(ModelStorage.key(snapshot.sx(), snapshot.sy(), snapshot.sz()), snapshot);
                }
            }
            clearMeshes();
            this.level = level;
            this.storage = engine.storage;
            this.boundEngine = engine;
            startBaseline(engine);
            for (var snapshot : carried.values()) {
                this.baseline.markUpdated(ModelStorage.key(snapshot.sx(), snapshot.sy(), snapshot.sz()));
                this.updates.add(new Update(this.storage, snapshot, true));
            }
            for (var pending : incoming) {
                this.baseline.markUpdated(ModelStorage.key(pending.snapshot.sx(), pending.snapshot.sy(), pending.snapshot.sz()));
                this.updates.add(pending);
            }
        }
    }

    @Override
    public void onResourceReload() {
        // 旧异步结果沿用现有代次门禁丢弃，仍占额度直到实际完成。
        this.worldGeneration++;
        this.bakeQueue.clear();
        this.shellQueue.clear();
        this.queued.clear();
        this.retries.clear();
        for (Entry entry : this.sections.values()) entry.closeMeshes();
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

    @Override
    public void addDebug(java.util.List<String> debug) {
        if (storage == null) return;
        debug.add(models.table + " unread=" + (baseline == null ? "done" : baseline.progress())
                + " detail=" + bakeQueue.size() + "+" + baking.size()
                + " shell=" + shellQueue.size() + "+" + shellBaking.size()
                + " zoom=" + (int)Math.sqrt(zoomRadiusSq) + "/" + zoomed.size()
                + " retry=" + retries.size() + " resident=" + residentMeshes.size());
    }

    // ---- 绘制 ----------------------------------------------------------

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (batch.section(s.sx(), s.sy(), s.sz())) batch.holders(s.holders());
        }
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (sampledTick != tickId && bakingEnabled && level == Minecraft.getInstance().level) {
            sampledTick = tickId;
            sampleZoom(viewport);
        }
        renderMeshes(pipeline, viewport, depthFunc, false);
    }

    @Override
    public void renderTranslucent(AbstractRenderPipeline pipeline,
                                  Viewport<?> viewport, int depthFunc) {
        renderMeshes(pipeline, viewport, depthFunc, true);
    }

    private void renderMeshes(AbstractRenderPipeline pipeline,
                              Viewport<?> viewport, int depthFunc, boolean translucent) {
        if (this.residentMeshes.isEmpty() || this.candidates.isEmpty() || !VoxyConfig.CONFIG.isRenderingEnabled()) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;
        if (translucent) pipeline.setupAndBindTranslucent(viewport);
        else pipeline.setupAndBindOpaque(viewport);

        double handoffDistanceSq = me.cortex.voxy.client.compat.SectionHandoff.distanceSquared();
        double maxDistance = VoxyConfig.CONFIG.createLodRadius();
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
                double farX = Math.abs(dx) + 8.0, farZ = Math.abs(dz) + 8.0;
                double handoffSq = farX * farX + farZ * farZ;
                if (handoffSq < handoffDistanceSq && me.cortex.voxy.client.compat.SectionHandoff.vanillaOwns(
                        source.sx(), source.sy(), source.sz())) continue;
                if (dx * dx + dy * dy + dz * dz > maxDistanceSq) continue;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!bound) {
                    // Section model snapshots already carry per-vertex sky/block light. The uniform-light
                    //variant is for moving structures and was previously fed (1,1), making these meshes
                    //effectively full-bright at night and in shade.
                    (translucent ? DistantShaders.forTranslucentPipeline(pipeline)
                            : DistantShaders.forPipeline(pipeline, false)).bind();
                    DistantShaders.bindTextures();
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(depthFunc);
                    glDepthMask(!translucent);
                    glDisable(GL_CULL_FACE);
                    if (translucent) {
                        glEnable(GL_BLEND);
                        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                    }
                    glEnable(GL_STENCIL_TEST);
                    glStencilFunc(GL_ALWAYS, 3, 0xFF);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    bound = true;
                }
                pipeline.staticMeshes.submit(pipeline, viewport, mesh, curved);
            }
            pipeline.staticMeshes.flush(pipeline, viewport);
            if (bound) {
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

    private static CpuMeshes bake(ModelSection snapshot, Map<Material, MaterialSample> materials, boolean coarse, boolean nativeLod) {
        DistantMeshBuilder opaqueBuilder = null, translucentBuilder = null;
        try {
            var solid = opaqueBuilder = new DistantMeshBuilder(nativeLod);
            var palette = coarse ? SectionShell.palette(snapshot, m -> !materials.get(m).translucent && m.state().canOcclude()) : null;
            var transparent = translucentBuilder = DistantMeshBuilder.translucent();
            for (var entry : snapshot.entries()) {
                int i = entry.index();
                me.cortex.voxy.api.SectionModelProvider.VertexSink sink = (material, face, x, y, z, u, v) -> {
                    var sample = materials.get(material);
                    int d = face.get3DDataValue();
                    float shade = switch (face) {
                        case DOWN -> 0.5f;
                        case NORTH, SOUTH -> 0.8f;
                        case WEST, EAST -> 0.6f;
                        default -> 1.0f;
                    };
                    var builder = sample.translucent ? transparent : solid;
                    builder.rawVertex((i & 15) + x, (i >>> 8) + y, ((i >>> 4) & 15) + z,
                            sample.u[d] + u * sample.du[d], sample.v[d] + v * sample.dv[d],
                            entry.light() >>> 4, Math.max(entry.light() & 15, sample.emission),
                            shade, d, sample.tint, sample.alpha, sample.customId);
                };
                if (coarse) SectionShell.emit(palette, i, sink);
                else entry.model().emit(sink);
            }
            var opaque = opaqueBuilder.assemble();
            try {
                return new CpuMeshes(opaque, translucentBuilder.assemble());
            } catch (Throwable t) {
                if (opaque != null) opaque.free();
                throw t;
            }
        } catch (Throwable t) {
            if (opaqueBuilder != null) opaqueBuilder.discard();
            if (translucentBuilder != null) translucentBuilder.discard();
            Logger.error("Baking section model mesh", t);
            return null;
        }
    }

    private static int multiply(int a, int b) {
        return (((((a >> 16) & 255) * ((b >> 16) & 255) / 255) & 255) << 16)
                | (((((a >> 8) & 255) * ((b >> 8) & 255) / 255) & 255) << 8)
                | (((a & 255) * (b & 255) / 255) & 255);
    }

    private static Map<Material, MaterialSample> prepareMaterials(ModelSection snapshot, boolean coarse) {
        var mc = Minecraft.getInstance();
        var samples = new HashMap<Material, MaterialSample>();
        var pos = new BlockPos(snapshot.sx() * 16 + 8, snapshot.sy() * 16 + 8, snapshot.sz() * 16 + 8);
        for (var material : coarse ? snapshot.coarseMaterials() : snapshot.materials()) {
            BlockState state = material.state();
            var modelData = ModelData.EMPTY;
            var model = mc.getBlockRenderer().getBlockModel(state);
            TextureAtlasSprite fallback = model.getParticleIcon(modelData);
            float[] u = new float[6], v = new float[6], du = new float[6], dv = new float[6];
            boolean translucent = false;
            var random = RandomSource.create(42);
            var layers = model.getRenderTypes(state, random, modelData);
            for (RenderType layer : layers) if (layer == RenderType.translucent()) translucent = true;
            for (Direction direction : DIRECTIONS) {
                TextureAtlasSprite sprite = fallback;
                for (RenderType layer : layers) {
                    random.setSeed(42);
                    var quads = model.getQuads(state, direction, random, modelData, layer);
                    if (!quads.isEmpty()) {
                        sprite = quads.getFirst().getSprite();
                        break;
                    }
                }
                int face = direction.get3DDataValue();
                du[face] = (sprite.getU1() - sprite.getU0()) * 0.999f;
                dv[face] = (sprite.getV1() - sprite.getV0()) * 0.999f;
                u[face] = sprite.getU0() + du[face] * 0.0005f;
                v[face] = sprite.getV0() + dv[face] * 0.0005f;
            }
            int color = material.argb();
            int alpha = (color >>> 24) & 0xFF;
            int tint = color & 0xFFFFFF;
            int blockTint = material.tint() ? mc.getBlockColors().getColor(state, mc.level, pos, 0) : -1;
            if (blockTint != -1) tint = multiply(tint, blockTint);
            samples.put(material, new MaterialSample(u, v, du, dv, tint, alpha, translucent || alpha < 255,
                    Math.clamp(state.getLightEmission(mc.level, pos), 0, 15), shaderMaterialId(state)));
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

    private static SectionOrder cameraOrder(Vec3 center) {
        var look = Minecraft.getInstance().gameRenderer.getMainCamera().getLookVector();
        return new SectionOrder(center, new Vec3(look.x(), look.y(), look.z()));
    }

    // The projection used by terrain includes spyglasses and FOV mods. Never retain the viewport
    // across frames, and never enlarge the entire spherical candidate set when zooming.
    private void sampleZoom(Viewport<?> view) {
        zoomRadiusSq = detailDistance == 0 || !models.zoomBoost() ? 0 : SectionShell.zoomRadiusSq(
                view.vanillaProjection.m11(), Minecraft.getInstance().options.fov().get(),
                detailDistance, VoxyConfig.CONFIG.createLodRadius());
        if (zoomRadiusSq == 0) return;
        for (var e : candidates) {
            if (!e.wantShell && e.zoomUntil == 0) continue;
            var section = e.snapshot;
            if (distanceSq(section, view.cameraX, view.cameraY, view.cameraZ) > zoomRadiusSq) continue;
            double x = section.sx() * 16.0, y = section.sy() * 16.0, z = section.sz() * 16.0;
            if (!DistantVisibility.isBoxVisible(view, x - 2, y - 2, z - 2, x + 18, y + 18, z + 18)) continue;
            e.zoomUntil = tickId + 20;
            if (zoomed.add(e)) retier(e);
        }
    }

    private void expireZoom() {
        for (var it = zoomed.iterator(); it.hasNext();) {
            var e = it.next();
            if (tickId < e.zoomUntil && candidates.contains(e)) continue;
            it.remove();
            e.zoomUntil = 0;
            if (candidates.contains(e)) retier(e);
        }
    }

    private void retier(Entry e) {
        // Remove before changing priority. Keep retry deadlines and existing meshes intact.
        if (bakeQueue.remove(e) || shellQueue.remove(e)) queued.remove(e);
        enqueue(e);
    }

    private void enqueue(Entry e) {
        var center = candidateCenter;
        double d2 = distanceSq(e.snapshot, center.x, center.y, center.z);
        boolean custom = detailDistance > 0 && !e.snapshot.coarseMaterials().isEmpty();
        e.wantShell = custom && e.zoomUntil == 0 && SectionShell.coarse(d2, detailDistance, !e.hasMesh() || e.shell);
        if ((e.bakeComplete && e.shell == e.wantShell) || baking.contains(e.key)
                || shellBaking.contains(e.key) || !queued.add(e)) return;
        e.priority = order.score(e.key);
        // Prioritize actual gaps at the vanilla handoff over invisible work under loaded terrain.
        if (d2 < vanillaInteriorSq && me.cortex.voxy.client.compat.SectionHandoff.vanillaOwns(
                e.snapshot.sx(), e.snapshot.sy(), e.snapshot.sz())) e.priority += 384;
        if (e.hasMesh()) e.priority += 64;
        if (e.zoomUntil != 0) e.priority -= 65536;
        (e.wantShell ? shellQueue : bakeQueue).add(e);
    }

    private void refreshCandidates(net.minecraft.world.phys.Vec3 center, double maxDistance, double maxDistanceSq) {
        double cameraX = center.x, cameraY = center.y, cameraZ = center.z;
        int bucketX = Math.floorDiv((int) Math.floor(cameraX), BUCKET_BLOCKS);
        int bucketZ = Math.floorDiv((int) Math.floor(cameraZ), BUCKET_BLOCKS);
        int refreshX = (int) Math.floor(cameraX);
        int refreshY = (int) Math.floor(cameraY);
        int refreshZ = (int) Math.floor(cameraZ);
        int radius = Math.max(1, (int) Math.ceil((maxDistance + CANDIDATE_PADDING) / BUCKET_BLOCKS) + 1);
        boolean tight = DistantMesh.memoryPressure();
        var nextOrder = cameraOrder(center);
        boolean turned = (!bakeQueue.isEmpty() || !shellQueue.isEmpty()) && order != null && nextOrder.forward().dot(order.forward()) < 0.866;
        if (!turned && tight == pressure && !this.candidatesDirty && !nativeCandidates.needsRefresh() && bucketX == this.lastBucketX && bucketZ == this.lastBucketZ
                && maxDistance == this.lastCandidateDistance && Math.abs(refreshY - this.lastRefreshY) < 32
                && radius == this.lastCandidateRadius && Math.abs(refreshX - this.lastRefreshX) < 32
                && Math.abs(refreshZ - this.lastRefreshZ) < 32) return;

        pressure = tight;
        candidateCenter = center;
        order = nextOrder;
        if (baseline != null && order.center().distanceToSqr(baselineCenter) > 128.0 * 128.0) {
            baselineCenter = center;
            baseline.reorder(order);
        }
        // The comparator reads an immutable score during membership. Rebuild both sets before
        // changing any score; this also drops old candidates immediately after teleporting.
        bakeQueue.clear();
        shellQueue.clear();
        queued.clear();
        queued.addAll(retries);
        nativeCandidates.reset(cameraX, cameraZ, 32);
        this.candidates.clear();
        // 候选覆盖下一次刷新前的三轴位移，精确距离仍在绘制时裁剪。
        NearbyBuckets.forEach(this.spatialBuckets, bucketX, bucketZ, radius, keys -> {
            for (var it = keys.iterator(); it.hasNext();) {
                long key = it.nextLong();
                Entry entry = this.sections.get(key);
                if (entry == null || distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > maxDistanceSq) continue;
                this.candidates.add(entry);
                nativeCandidates.offer(entry, entry.snapshot.sx(), entry.snapshot.sz());
                enqueue(entry);
            }
        });

        double farSq = tight ? maxDistanceSq : (maxDistance + BUCKET_BLOCKS * 2.0) * (maxDistance + BUCKET_BLOCKS * 2.0);
        // resident 独立于可见候选，缓慢穿过保留带后仍能回收。
        for (var iterator = this.residentMeshes.iterator(); iterator.hasNext();) {
            Entry entry = iterator.next();
            if (distanceSq(entry.snapshot, cameraX, cameraY, cameraZ) > farSq) {
                entry.closeMeshes();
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

    private void scheduleBakes() {
        int remaining = MAX_BAKE_CHECKS_PER_TICK;
        long now = System.nanoTime();
        while (remaining > 0 && !this.retries.isEmpty() && now - this.retries.first().retryAfterNanos >= 0) {
            var retry = retries.pollFirst();
            queued.remove(retry);
            if (candidates.contains(retry)) enqueue(retry);
            remaining--;
        }
        scheduleLane(bakeQueue, baking, MAX_BAKES_IN_FLIGHT, false);
    }

    private void scheduleLane(TreeSet<Entry> queue, LongLinkedOpenHashSet inFlight, int limit, boolean coarse) {
        long deadline = System.nanoTime() + 1_500_000L;
        int remaining = MAX_BAKE_CHECKS_PER_TICK;
        while (remaining-- > 0 && inFlight.size() < limit && !queue.isEmpty()) {
            Entry entry = queue.pollFirst();
            queued.remove(entry);
            if (sections.get(entry.key) != entry || !candidates.contains(entry)) continue;
            submit(entry, coarse);
            if (System.nanoTime() >= deadline) break;
        }
    }

    private void submit(Entry entry, boolean coarse) {
        long key = entry.key;
        var inFlight = coarse ? shellBaking : baking;
        var results = coarse ? completedShells : completedBakes;
        var executor = coarse ? shellExecutor : bakeExecutor;
        int generation = worldGeneration;
        var snapshot = entry.snapshot;
        int revision = entry.revision;
        double radiusSq = uploadRadiusSq;
        inFlight.add(key);
        try {
            // A provider supplying its own shell does not need eight additional voxelized LODs.
            boolean nativeLod = models.nativeLod() && (detailDistance == 0 || snapshot.coarseMaterials().isEmpty());
            var source = snapshot.resolved(k -> {
                Entry parent = sections.get(k);
                return parent == null ? null : parent.snapshot;
            });
            var materials = prepareMaterials(source, coarse);
            executor.execute(() -> {
                var center = candidateCenter;
                CpuMeshes mesh = null;
                try {
                    if (generation == worldGeneration && revision == entry.revision && center != null
                            && distanceSq(snapshot, center.x, center.y, center.z) <= radiusSq) {
                        mesh = bake(source, materials, coarse, nativeLod);
                    } else {
                        results.add(new BakeResult(key, generation, revision, null, null, coarse));
                        return;
                    }
                } catch (Throwable t) {
                    Logger.error("Baking section model mesh", t);
                }
                results.add(new BakeResult(key, generation, revision, snapshot, mesh, coarse));
            });
        } catch (Throwable t) {
            inFlight.remove(key);
            retryBake(key, entry);
            Logger.error("Scheduling section model bake", t);
        }
    }

    private long prepareUpload(BakeResult r) {
        Entry entry = sections.get(r.key);
        var mc = Minecraft.getInstance();
        var center = candidateCenter;
        boolean nearby = center != null && entry != null && mc.level == level && VoxyConfig.CONFIG.isRenderingEnabled()
                && distanceSq(entry.snapshot, center.x, center.y, center.z) <= uploadRadiusSq;
        var inFlight = r.coarse ? shellBaking : baking;
        if (!nearby || r.generation != worldGeneration || entry.snapshot != r.snapshot || entry.revision != r.revision
                || r.coarse != entry.wantShell) {
            inFlight.remove(r.key);
            if (r.mesh != null) r.mesh.free();
            if (nearby && order != null) enqueue(entry);
            return -1;
        }
        if (r.mesh == null) {
            inFlight.remove(r.key);
            retryBake(r.key, entry);
            return -1;
        }
        return (r.mesh.opaque == null ? 0L : r.mesh.opaque.byteSize())
                + (r.mesh.translucent == null ? 0L : r.mesh.translucent.byteSize());
    }

    private void upload(BakeResult result) {
        (result.coarse ? shellBaking : baking).remove(result.key);
        Entry entry = sections.get(result.key);
        DistantMesh opaque = null, translucent = null;
        try {
            opaque = DistantMeshBuilder.uploadStatic(result.mesh.opaque);
            translucent = DistantMeshBuilder.upload(result.mesh.translucent);
            entry.closeMeshes();
            entry.opaqueMesh = opaque;
            entry.translucentMesh = translucent;
            entry.bakeComplete = true;
            entry.shell = result.coarse;
            if (entry.hasMesh()) this.residentMeshes.add(entry);
            else this.residentMeshes.remove(entry);
        } catch (Throwable t) {
            if (opaque != null) opaque.free();
            if (translucent != null) translucent.free();
            retryBake(result.key, entry);
            Logger.error("Uploading section model mesh", t);
        } finally {
            result.mesh.free();
        }
    }

    private void pauseBakes() {
        if (bakingEnabled) {
            bakingEnabled = false;
            worldGeneration++;
            candidatesDirty = true;
            bakeQueue.clear();
            shellQueue.clear();
            retries.clear();
            queued.clear();
        }
        discardCompletedBakes();
    }

    private void discardCompletedBakes() {
        uploads.reset();
        shellUploads.reset();
        discardResults(completedShells);
        discardResults(completedBakes);
    }

    private void discardResults(ConcurrentLinkedQueue<BakeResult> queue) {
        BakeResult result;
        while ((result = queue.poll()) != null) {
            (result.coarse ? shellBaking : baking).remove(result.key);
            if (result.mesh != null) result.mesh.free();
            this.candidatesDirty = true;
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
        for (var entry : this.sections.values()) entry.closeMeshes();
        this.residentMeshes.clear();
        this.sections.clear();
        dependents.clear();
        zoomed.clear();
        zoomRadiusSq = 0;
        this.deletedSections.clear();
        this.spatialBuckets.clear();
        nativeCandidates.clear();
        this.candidates.clear();
        this.bakeQueue.clear();
        this.shellQueue.clear();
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
        if (this.storage == null || this.boundEngine == null || !this.boundEngine.isLive()) return;
        drainUpdates(Integer.MAX_VALUE, null, 0.0);
    }

    private int drainUpdates(int limit, Vec3 camera, double maxDistanceSq) {
        Update update;
        int applied = 0;
        while (applied < limit && (update = this.updates.poll()) != null) {
            applied++;
            if (update.storage != this.storage) continue;
            var snapshot = update.snapshot;
            long key = ModelStorage.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
            if (this.baseline != null) this.baseline.markUpdated(key);
            installSnapshot(snapshot, update.persist, camera, maxDistanceSq);
        }
        return applied;
    }

    private void installSnapshot(ModelSection snapshot, boolean persist, Vec3 camera, double maxDistanceSq) {
        long key = ModelStorage.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
        if (persist) snapshot = models.carry(this.storage, snapshot);
        Entry old = this.sections.get(key);
        if (old != null && old.snapshot.entries().equals(snapshot.entries())) return;
        if (old != null) {
            for (long parent : old.snapshot.dependencies()) {
                var children = dependents.get(parent);
                if (children != null && children.remove(old) && children.isEmpty()) dependents.remove(parent);
            }
            this.bakeQueue.remove(old);
            this.shellQueue.remove(old);
            this.retries.remove(old);
            this.queued.remove(old);
        }
        if (snapshot.entries().isEmpty()) {
            if (old != null) {
                this.sections.remove(key);
                invalidateDependents(key);
                zoomed.remove(old);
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
        for (long parent : snapshot.dependencies()) {
            if (parent != key) dependents.computeIfAbsent(parent, ignored -> new HashSet<>()).add(entry);
        }
        invalidateDependents(key);
        if (near && !candidatesDirty) enqueue(entry);
    }

    // A parent can arrive after its dependents during storage replay. Keep the last mesh
    // visible while rebaking; never recursively invalidate or rewrite the stored children.
    private void invalidateDependents(long key) {
        var children = dependents.get(key);
        if (children == null) return;
        for (var child : children) {
            child.revision++;
            child.bakeComplete = false;
            if (!candidatesDirty && candidates.contains(child)) enqueue(child);
        }
    }

    private void startBaseline(me.cortex.voxy.common.world.WorldEngine engine) {
        this.storageLoaded = true;
        var mc = Minecraft.getInstance();
        var center = mc.player == null ? mc.gameRenderer.getMainCamera().getPosition() : mc.player.position();
        baselineCenter = center;
        this.baseline = new AuxiliaryTableLoader<>(engine, models.table,
                (key, data) -> models.baseline(engine.storage, key, data),
                snapshot -> 576L + snapshot.entries().size() * 128L + snapshot.materials().size() * 32L, cameraOrder(center));
        for (long key : this.sections.keySet()) this.baseline.markUpdated(key);
        for (long key : this.deletedSections) this.baseline.markUpdated(key);
    }

    private void drainBaseline(int limit, Vec3 camera, double maxDistanceSq) {
        if (this.baseline == null) return;
        this.baseline.drain(limit, (key, snapshot) -> installSnapshot(snapshot, false, camera, maxDistanceSq));
        if (this.baseline.isFinished()) {
            models.baselineComplete(this.storage);
            this.baseline.close();
            this.baseline = null;
        }
    }

    private void cancelBaseline() {
        if (this.baseline != null) this.baseline.close();
        this.baseline = null;
        this.storageLoaded = false;
    }

    private static double distanceSq(ModelSection snapshot, double x, double y, double z) {
        double dx = snapshot.sx() * 16.0 + 8.0 - x;
        double dy = snapshot.sy() * 16.0 + 8.0 - y;
        double dz = snapshot.sz() * 16.0 + 8.0 - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private record Update(SectionStorage storage, ModelSection snapshot, boolean persist) {}
    private record MaterialSample(float[] u, float[] v, float[] du, float[] dv, int tint, int alpha, boolean translucent,
                                  int emission, int customId) {}
    private record CpuMeshes(DistantMeshBuilder.CpuMesh opaque, DistantMeshBuilder.CpuMesh translucent) {
        void free() {
            if (opaque != null) opaque.free();
            if (translucent != null) translucent.free();
        }
    }
    // 取消的任务只归还在途名额，空快照不会触发失败重试。
    private record BakeResult(long key, int generation, int revision, ModelSection snapshot,
                              CpuMeshes mesh, boolean coarse) {}
    private static final class Entry {
        final long key;
        double priority;
        volatile int revision;
        ModelSection snapshot;
        DistantMesh opaqueMesh;
        DistantMesh translucentMesh;
        long bucket;
        boolean bakeComplete;
        boolean shell, wantShell;
        long retryAfterNanos, zoomUntil;
        Entry(ModelSection snapshot) {
            this.snapshot = snapshot;
            key = ModelStorage.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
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
