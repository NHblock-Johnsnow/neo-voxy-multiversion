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

    public static void accept(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot) {
        LittleTilesDistantRenderer renderer = active;
        if (renderer != null) {
            synchronized (renderer.updates) {
                renderer.updates.add(new Update(storage, snapshot, true));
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
        if (this.storage != engine.storage || this.level != mc.level) {
            bindStorage(engine, mc.level);
        }
        if (!this.storageLoaded) {
            startBaseline(engine);
        }

        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double maxDistance = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantLittleTilesMaxChunks);
        double prefetchDistanceSq = (maxDistance + CANDIDATE_PADDING) * (maxDistance + CANDIDATE_PADDING);
        boolean enabled = VoxyConfig.CONFIG.isRenderingEnabled() && VoxyConfig.CONFIG.distantLittleTiles;
        if (enabled && (!sections.isEmpty() || !candidates.isEmpty())) {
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
            var carried = new HashMap<Long, LittleTilesCompat.SectionSnapshot>();
            if (sameLevel) {
                for (var entry : this.sections.long2ObjectEntrySet()) {
                    carried.put(entry.getLongKey(), entry.getValue().snapshot);
                }
                // 已消费的删除也要迁移，不能让新存储的旧快照复活。
                for (long key : this.deletedSections) {
                    carried.put(key, new LittleTilesCompat.SectionSnapshot(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key),
                            java.util.List.of(), java.util.List.of(), new long[64]));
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
            for (var snapshot : carried.values()) {
                this.baseline.markUpdated(LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz()));
                this.updates.add(new Update(this.storage, snapshot, true));
            }
            for (var pending : incoming) {
                this.baseline.markUpdated(LittleTilesStore.key(pending.snapshot.sx(), pending.snapshot.sy(), pending.snapshot.sz()));
                this.updates.add(pending);
            }
        }
    }

    @Override
    public void onResourceReload() {
        // 旧异步结果沿用现有代次门禁丢弃，仍占额度直到实际完成。
        this.worldGeneration++;
        this.bakeQueue.clear();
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

    // ---- 绘制 ----------------------------------------------------------

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantLittleTiles || level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (batch.section(s.sx(), s.sy(), s.sz())) batch.holders(s.holders());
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
        if (translucent) pipeline.setupAndBindTranslucent(viewport);
        else pipeline.setupAndBindOpaque(viewport);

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
                double farX = Math.abs(dx) + 8.0, farZ = Math.abs(dz) + 8.0;
                double handoffSq = farX * farX + farZ * farZ;
                if (handoffSq < handoffDistanceSq && me.cortex.voxy.client.compat.SectionHandoff.vanillaOwns(
                        source.sx(), source.sy(), source.sz())) continue;
                if (dx * dx + dy * dy + dz * dz > maxDistanceSq) continue;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!bound) {
                    //LittleTiles snapshots already carry per-vertex sky/block light. The uniform-light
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

    private static CpuMeshes bake(LittleTilesCompat.SectionSnapshot snapshot, MaterialSample[] materials) {
        var occupied = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(snapshot.cells().size());
        occupied.defaultReturnValue(-1);
        for (var cell : snapshot.cells()) occupied.put(cell.coordinate(), cell.material());
        DistantMeshBuilder opaqueBuilder = null, translucentBuilder = null;
        try {
            opaqueBuilder = new DistantMeshBuilder();
            translucentBuilder = DistantMeshBuilder.translucent();
            for (var cell : snapshot.cells()) {
                int coordinate = cell.coordinate();
                int x = coordinate & 127, z = (coordinate >>> 7) & 127, y = (coordinate >>> 14) & 127;
                float x0 = x / 8.0f, y0 = y / 8.0f, z0 = z / 8.0f;
                float x1 = x0 + 0.125f, y1 = y0 + 0.125f, z1 = z0 + 0.125f;
                var material = materials[cell.material()];
                var builder = material.translucent ? translucentBuilder : opaqueBuilder;
                int sky = (cell.light() >>> 4) & 15;
                int block = Math.max(cell.light() & 15, material.emission);
                if (x == 0 || exposesFace(cell.material(), occupied.get(coordinate - 1), materials)) face(builder, Direction.WEST, x0,y0,z0,x1,y1,z1,material,sky,block);
                if (x == 127 || exposesFace(cell.material(), occupied.get(coordinate + 1), materials)) face(builder, Direction.EAST, x0,y0,z0,x1,y1,z1,material,sky,block);
                if (y == 0 || exposesFace(cell.material(), occupied.get(coordinate - (1 << 14)), materials)) face(builder, Direction.DOWN, x0,y0,z0,x1,y1,z1,material,sky,block);
                if (y == 127 || exposesFace(cell.material(), occupied.get(coordinate + (1 << 14)), materials)) face(builder, Direction.UP, x0,y0,z0,x1,y1,z1,material,sky,block);
                if (z == 0 || exposesFace(cell.material(), occupied.get(coordinate - (1 << 7)), materials)) face(builder, Direction.NORTH, x0,y0,z0,x1,y1,z1,material,sky,block);
                if (z == 127 || exposesFace(cell.material(), occupied.get(coordinate + (1 << 7)), materials)) face(builder, Direction.SOUTH, x0,y0,z0,x1,y1,z1,material,sky,block);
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
            Logger.error("Baking LittleTiles LOD mesh", t);
            return null;
        }
    }

    private static boolean exposesFace(int material, int neighbor, MaterialSample[] materials) {
        // 不同透明材质保留交界，透明邻居也不能遮住实体表面。
        return neighbor == -1 || (neighbor != material && materials[neighbor].translucent);
    }

    private static void face(DistantMeshBuilder b, Direction d, float x0,float y0,float z0,float x1,float y1,float z1,
                             MaterialSample material, int sky, int block) {
        float shade = switch (d) { case DOWN -> 0.5f; case NORTH, SOUTH -> 0.8f; case WEST, EAST -> 0.6f; default -> 1.0f; };
        float[][] p = switch (d) {
            case DOWN -> new float[][]{{x0,y0,z1},{x1,y0,z1},{x1,y0,z0},{x0,y0,z0}};
            case UP -> new float[][]{{x0,y1,z0},{x1,y1,z0},{x1,y1,z1},{x0,y1,z1}};
            case NORTH -> new float[][]{{x1,y0,z0},{x1,y1,z0},{x0,y1,z0},{x0,y0,z0}};
            case SOUTH -> new float[][]{{x0,y0,z1},{x0,y1,z1},{x1,y1,z1},{x1,y0,z1}};
            case WEST -> new float[][]{{x0,y0,z0},{x0,y1,z0},{x0,y1,z1},{x0,y0,z1}};
            case EAST -> new float[][]{{x1,y0,z1},{x1,y1,z1},{x1,y1,z0},{x1,y0,z0}};
        };
        int face = d.get3DDataValue();
        for(int i=0;i<4;i++) b.rawVertex(p[i][0],p[i][1],p[i][2],material.u[face],material.v[face],
                sky,block,shade,face,material.tint,material.alpha,material.customId);
    }

    private static int multiply(int a, int b) {
        return (((((a >> 16) & 255) * ((b >> 16) & 255) / 255) & 255) << 16)
                | (((((a >> 8) & 255) * ((b >> 8) & 255) / 255) & 255) << 8)
                | (((a & 255) * (b & 255) / 255) & 255);
    }

    private static MaterialSample[] prepareMaterials(LittleTilesCompat.SectionSnapshot snapshot) {
        var mc = Minecraft.getInstance();
        var samples = new MaterialSample[snapshot.materials().size()];
        var pos = new BlockPos(snapshot.sx() * 16 + 8, snapshot.sy() * 16 + 8, snapshot.sz() * 16 + 8);
        for (int i = 0; i < samples.length; i++) {
            BlockState state = snapshot.materials().get(i).state();
            var modelData = ModelData.EMPTY;
            var model = mc.getBlockRenderer().getBlockModel(state);
            TextureAtlasSprite fallback = model.getParticleIcon(modelData);
            float[] u = new float[6], v = new float[6];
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
                u[face] = (sprite.getU0() + sprite.getU1()) * 0.5f;
                v[face] = (sprite.getV0() + sprite.getV1()) * 0.5f;
            }
            int color = snapshot.materials().get(i).color();
            int alpha = (color >>> 24) & 0xFF;
            int tint = color & 0xFFFFFF;
            int blockTint = mc.getBlockColors().getColor(state, mc.level, pos, 0);
            if (blockTint != -1) tint = multiply(tint, blockTint);
            samples[i] = new MaterialSample(u, v, tint, alpha, translucent || alpha < 255,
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
                    var center = candidateCenter;
                    if (generation != worldGeneration || revision != entry.revision
                            || distanceSq(snapshot, center.x, center.y, center.z) > maxDistanceSq) {
                        completedBakes.add(new BakeResult(key, generation, null, null));
                        return;
                    }
                    CpuMeshes mesh = null;
                    try {
                        mesh = bake(snapshot, materials);
                    } catch (Throwable t) {
                        Logger.error("Baking LittleTiles LOD mesh", t);
                    }
                    this.completedBakes.add(new BakeResult(key, generation, snapshot, mesh));
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                this.baking.remove(key);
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
        if (r.mesh == null) {
            baking.remove(r.key);
            retryBake(r.key, entry);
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
            opaque = DistantMeshBuilder.uploadStatic(result.mesh.opaque);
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
            retries.clear();
            queued.clear();
        }
        discardCompletedBakes();
    }

    private void discardCompletedBakes() {
        uploads.reset();
        BakeResult result;
        while ((result = this.completedBakes.poll()) != null) {
            this.baking.remove(result.key);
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
        if (this.storage == null || this.boundEngine == null || !this.boundEngine.isLive()) return;
        drainUpdates(Integer.MAX_VALUE, null, 0.0);
        for (var entry : this.sections.values()) {
            LittleTilesStore.save(this.storage, entry.snapshot);
        }
        try {
            this.storage.flush();
        } catch (Throwable t) {
            Logger.error("Flushing LittleTiles LOD snapshots", t);
        }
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
            installSnapshot(snapshot, update.persist, camera, maxDistanceSq);
        }
        return applied;
    }

    private void installSnapshot(LittleTilesCompat.SectionSnapshot snapshot, boolean persist, Vec3 camera, double maxDistanceSq) {
        long key = LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz());
        if (persist) LittleTilesStore.save(this.storage, snapshot);
        Entry old = this.sections.get(key);
        if (old != null) {
            this.bakeQueue.remove(old);
            this.retries.remove(old);
            this.queued.remove(old);
        }
        if (snapshot.cells().isEmpty()) {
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
        if (near && !candidatesDirty && !this.baking.contains(key) && this.queued.add(entry)) this.bakeQueue.add(entry);
    }

    private void startBaseline(me.cortex.voxy.common.world.WorldEngine engine) {
        this.storageLoaded = true;
        this.baseline = new AuxiliaryTableLoader<>(engine, LittleTilesStore.TABLE, (key, value) -> {
            var snapshot = LittleTilesStore.decode(value);
            return snapshot != null && LittleTilesStore.key(snapshot.sx(), snapshot.sy(), snapshot.sz()) == key ? snapshot : null;
        }, snapshot -> 576L + snapshot.cells().size() * 40L + snapshot.materials().size() * 32L);
        for (long key : this.sections.keySet()) this.baseline.markUpdated(key);
        for (long key : this.deletedSections) this.baseline.markUpdated(key);
    }

    private void drainBaseline(int limit, Vec3 camera, double maxDistanceSq) {
        if (this.baseline == null) return;
        this.baseline.drain(limit, (key, snapshot) -> installSnapshot(snapshot, false, camera, maxDistanceSq));
        if (this.baseline.isFinished()) {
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

    private record Update(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot, boolean persist) {}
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
                              CpuMeshes mesh) {}
    private static final class Entry {
        volatile int revision;
        LittleTilesCompat.SectionSnapshot snapshot;
        DistantMesh opaqueMesh;
        DistantMesh translucentMesh;
        long bucket;
        boolean bakeComplete;
        long retryAfterNanos;
        Entry(LittleTilesCompat.SectionSnapshot snapshot) { this.snapshot = snapshot; }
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
