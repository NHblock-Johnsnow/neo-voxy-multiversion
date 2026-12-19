package me.cortex.voxy.client.compat.ae2;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.client.compat.MeshUploadBudget;
import me.cortex.voxy.client.compat.AuxiliaryTableLoader;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.SectionHandoff;
import me.cortex.voxy.client.core.rendering.LodBoundaryFade;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.ae2.Ae2Compat;
import me.cortex.voxy.commonImpl.compat.ae2.Ae2Store;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.model.data.ModelData;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

/**
 * 应用能源 2（AE2）全系列线缆、简化面板部件与 6 向分面伪装板的远景多级 LOD 渲染器。
 */
public final class Ae2DistantRenderer implements LodPipelineHooks.Renderer {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int BUCKET_SHIFT = 3, BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int MAX_BAKES_IN_FLIGHT = 2, MAX_RUN_LENGTH = 4;
    private static final double CANDIDATE_PADDING = 58.0;
    private static final float[] SHADE_BY_DIR = {0.5f, 1.0f, 0.8f, 0.8f, 0.6f, 0.6f};
    private static final Direction[] PART_SEARCH_DIRS = {
            Direction.NORTH, Direction.SOUTH, Direction.UP, Direction.DOWN, Direction.WEST, Direction.EAST
    };
    private static volatile Ae2DistantRenderer active;

    private final ConcurrentLinkedQueue<Update> updates = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BakeResult> completedBakes = new ConcurrentLinkedQueue<>();
    private final MeshUploadBudget<BakeResult> uploads = new MeshUploadBudget<>(
            completedBakes, this::prepareUpload, this::upload, this::schedulePending);
    private volatile int worldGeneration;
    private boolean bakingEnabled;
    private double uploadRadiusSq;
    private final Long2ObjectOpenHashMap<Entry> sections = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<LongLinkedOpenHashSet> spatialBuckets = new Long2ObjectOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<Entry> candidates = new ReferenceLinkedOpenHashSet<>();
    private final NativeDepthProtection.Candidates<Entry> nativeCandidates = new NativeDepthProtection.Candidates<>();
    private final HashSet<Entry> residentMeshes = new HashSet<>();
    private final ReferenceLinkedOpenHashSet<Entry> bakeQueue = new ReferenceLinkedOpenHashSet<>();
    // 切换世界不会取消后台任务，收到结果后再释放名额。
    private final LongOpenHashSet baking = new LongOpenHashSet();
    private final Map<BlockState, FacadeVisual> facadeCache = new HashMap<>();
    private final Map<Item, SpriteVisual> partCache = new HashMap<>();
    private final SpriteVisual[] cableCache = new SpriteVisual[6 * 17];
    private final short[] bakerGrid = new short[4096];
    private final ExecutorService bakeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Voxy AE2 cable baker");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private SectionStorage storage;
    private AuxiliaryTableLoader<Ae2Compat.SectionSnapshot> baseline;
    private ClientLevel level;
    private long bakeTick;
    private boolean storageLoaded, candidatesDirty = true;
    private float[] cachedWhiteUv;
    private int lastBucketX = Integer.MIN_VALUE, lastBucketZ = Integer.MIN_VALUE;
    private int lastRefreshX = Integer.MIN_VALUE, lastRefreshY = Integer.MIN_VALUE, lastRefreshZ = Integer.MIN_VALUE;
    private boolean pressure;
    private volatile net.minecraft.world.phys.Vec3 candidateCenter;
    private double lastCandidateDistance = -1;
    private int lastCandidateRadius = -1;

    public Ae2DistantRenderer() {
        Arrays.fill(this.bakerGrid, (short) -1);
        active = this;
    }

    public static void accept(SectionStorage storage, Ae2Compat.SectionSnapshot snapshot) {
        Ae2DistantRenderer r = active;
        if (r != null) r.updates.add(new Update(storage, snapshot));
    }

    @SubscribeEvent
    public void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        WorldEngine engine = mc.level == null ? null : WorldIdentifier.ofEngineNullable(mc.level);
        if (engine == null || !engine.isLive()) {
            cancelBaseline();
            pauseBakes();
            return;
        }
        if (this.storage != engine.storage || this.level != mc.level) bindStorage(engine, mc.level);
        if (!this.storageLoaded && this.baseline == null) {
            this.baseline = new AuxiliaryTableLoader<>(engine, Ae2Store.TABLE,
                    (k, b) -> Ae2Store.decode(b), s -> s.entries().size() * 24L);
            this.baseline.start();
        }

        var cam = mc.gameRenderer.getMainCamera().getPosition();
        double maxDist = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantAe2CablesMaxChunks);
        double prefetchSq = (maxDist + CANDIDATE_PADDING) * (maxDist + CANDIDATE_PADDING);
        boolean enabled = VoxyConfig.CONFIG.isRenderingEnabled() && VoxyConfig.CONFIG.distantAe2Cables;
        if (enabled && (!sections.isEmpty() || !candidates.isEmpty())) {
            refreshCandidates(cam, maxDist, prefetchSq);
            // 局部更新和在途任务沿用候选集中心，避免相机折返时漏掉边缘区段。
            cam = candidateCenter;
        } else {
            candidatesDirty = true;
        }
        drainBaseline(256 - drainUpdates(this.baseline == null ? 256 : 192, cam, prefetchSq), cam, prefetchSq);
        if (!enabled) { pauseBakes(); return; }
        bakeTick++;
        bakingEnabled = true;
        uploadRadiusSq = prefetchSq;
        if (completedBakes.isEmpty()) schedulePending();
        else uploads.ready();
    }

    private void schedulePending() {
        if (bakeQueue.isEmpty()) return;
        var center = candidateCenter;
        scheduleBakes(center.x, center.y, center.z, uploadRadiusSq);
    }

    private void bindStorage(WorldEngine engine, ClientLevel level) {
        cancelBaseline();
        clearMeshes();
        this.level = level;
        this.storage = engine.storage;
        this.storageLoaded = false;
        this.baseline = new AuxiliaryTableLoader<>(engine, Ae2Store.TABLE,
                (k, b) -> Ae2Store.decode(b), s -> s.entries().size() * 24L);
        this.baseline.start();
    }

    @Override
    public void onResourceReload() {
        this.worldGeneration++;
        this.bakeQueue.clear();
        this.cachedWhiteUv = null;
        this.facadeCache.clear();
        this.partCache.clear();
        Arrays.fill(this.cableCache, null);
        for (Entry e : this.sections.values()) {
            e.failures = 0;
            e.closeMesh();
        }
        this.residentMeshes.clear();
        this.candidatesDirty = true;
        discardCompletedBakes();
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        cancelBaseline();
        clearMeshes();
        this.storage = null;
        this.level = null;
        this.storageLoaded = false;
        this.updates.clear();
        this.cachedWhiteUv = null;
        this.facadeCache.clear();
        this.partCache.clear();
        Arrays.fill(this.cableCache, null);
    }

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantAe2Cables || level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (batch.section(s.sx(), s.sy(), s.sz())) batch.holders(s.holders());
        }
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.residentMeshes.isEmpty() || this.candidates.isEmpty() || !VoxyConfig.CONFIG.isRenderingEnabled() || !VoxyConfig.CONFIG.distantAe2Cables) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;
        pipeline.setupAndBindOpaque(viewport);

        var boundary = LodBoundaryFade.getDistances();
        double handoffSq = SectionHandoff.distanceSquared();
        boolean bypassFade = boundary.enabled();
        double maxDist = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantAe2CablesMaxChunks);
        double maxDistSq = maxDist * maxDist;
        boolean bound = false, curved = false;

        try {
            for (Entry entry : this.candidates) {
                DistantMesh mesh = entry.mesh;
                if (mesh == null) continue;
                var s = entry.snapshot;
                double ox = s.sx() * 16.0, oy = s.sy() * 16.0, oz = s.sz() * 16.0;
                double dx = ox + 8.0 - viewport.cameraX, dy = oy + 8.0 - viewport.cameraY, dz = oz + 8.0 - viewport.cameraZ;
                if (dx * dx + dy * dy + dz * dz > maxDistSq) continue;
                double fx = Math.abs(dx) + 8.0, fz = Math.abs(dz) + 8.0;
                if (fx * fx + fz * fz < handoffSq && SectionHandoff.vanillaOwns(s.sx(), s.sy(), s.sz())) continue;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!bound) {
                    DistantShaders.forPipeline(pipeline, false).bind();
                    DistantShaders.bindTextures();
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(depthFunc);
                    glDepthMask(true);
                    glDisable(GL_CULL_FACE);
                    glDisable(GL_BLEND);
                    if (bypassFade) {
                        // 跳过地形抖动，仅给通过深度测试的模型像素保留真实深度。
                        glEnable(GL_STENCIL_TEST);
                        glStencilFunc(GL_ALWAYS, 3, 0xFF);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    }
                    bound = true;
                }
                pipeline.staticMeshes.submit(pipeline, viewport, mesh, curved);
            }
            pipeline.staticMeshes.flush(pipeline, viewport);
        } finally {
            if (bound) {
                if (bypassFade) {
                    glStencilFunc(GL_EQUAL, 1, 0x1);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
                }
                glUseProgram(0);
                glBindVertexArray(0);
                glEnable(GL_CULL_FACE);
            }
        }
    }

    private void cancelBaseline() {
        if (this.baseline != null) { this.baseline.close(); this.baseline = null; }
    }

    private void drainBaseline(int limit, net.minecraft.world.phys.Vec3 cam, double prefetchSq) {
        if (this.baseline == null || limit <= 0) return;
        this.baseline.drain(limit, (k, s) -> applySnapshot(s, cam, prefetchSq));
        if (this.baseline.isFinished()) { this.baseline.close(); this.baseline = null; this.storageLoaded = true; }
    }

    private int drainUpdates(int limit, net.minecraft.world.phys.Vec3 cam, double prefetchSq) {
        int n = 0;
        for (Update u; n < limit && (u = this.updates.poll()) != null; ) {
            if (u.storage != this.storage) continue;
            if (this.baseline != null) this.baseline.markUpdated(Ae2Store.key(u.snapshot.sx(), u.snapshot.sy(), u.snapshot.sz()));
            applySnapshot(u.snapshot, cam, prefetchSq);
            n++;
        }
        return n;
    }

    private void applySnapshot(Ae2Compat.SectionSnapshot s, net.minecraft.world.phys.Vec3 cam, double prefetchSq) {
        long key = Ae2Store.key(s.sx(), s.sy(), s.sz());
        if (s.entries().isEmpty()) {
            Entry removed = this.sections.remove(key);
            if (removed != null) {
                var set = this.spatialBuckets.get(bucketKey(s.sx(), s.sz()));
                if (set != null && set.remove(key) && set.isEmpty()) this.spatialBuckets.remove(bucketKey(s.sx(), s.sz()));
                removed.revision++;
                removed.closeMesh();
                this.residentMeshes.remove(removed);
                this.bakeQueue.remove(removed);
                if (this.candidates.remove(removed)) nativeCandidates.remove(removed);
            }
            return;
        }
        boolean near = distanceSq(s, cam.x, cam.y, cam.z) <= prefetchSq;
        Entry existing = this.sections.get(key);
        if (existing == null) {
            existing = new Entry(s);
            this.sections.put(key, existing);
            this.spatialBuckets.computeIfAbsent(bucketKey(s.sx(), s.sz()), k -> new LongLinkedOpenHashSet()).add(key);
            if (!candidatesDirty && near) {
                candidates.add(existing);
                nativeCandidates.offer(existing, s.sx(), s.sz());
            }
        } else {
            existing.failures = 0;
            existing.revision++;
            existing.snapshot = s;
            existing.baked = false;
        }
        if (near && !candidatesDirty && !this.baking.contains(key)) this.bakeQueue.add(existing);
    }

    private void refreshCandidates(net.minecraft.world.phys.Vec3 center, double maxDist, double prefetchSq) {
        double cx = center.x, cy = center.y, cz = center.z;
        int bx = Math.floorDiv((int) Math.floor(cx), BUCKET_BLOCKS);
        int bz = Math.floorDiv((int) Math.floor(cz), BUCKET_BLOCKS);
        int ix = (int) Math.floor(cx), iy = (int) Math.floor(cy), iz = (int) Math.floor(cz);
        int radius = (int) Math.ceil((maxDist + CANDIDATE_PADDING) / BUCKET_BLOCKS);
        boolean tight = DistantMesh.memoryPressure();
        if (tight == pressure && !this.candidatesDirty && !nativeCandidates.needsRefresh() && bx == this.lastBucketX && bz == this.lastBucketZ && radius == this.lastCandidateRadius
                && Math.abs(ix - this.lastRefreshX) < 16 && Math.abs(iy - this.lastRefreshY) < 16
                && Math.abs(iz - this.lastRefreshZ) < 16 && maxDist == this.lastCandidateDistance) return;

        pressure = tight;
        candidateCenter = center;
        nativeCandidates.reset(cx, cz, 16);
        this.candidates.clear();
        double evictSq = tight ? prefetchSq : (maxDist + CANDIDATE_PADDING * 2.0) * (maxDist + CANDIDATE_PADDING * 2.0);
        NearbyBuckets.forEach(this.spatialBuckets, bx, bz, radius, bucket -> {
            for (var keys = bucket.iterator(); keys.hasNext();) {
                long key = keys.nextLong();
                Entry e = this.sections.get(key);
                if (e != null && distanceSq(e.snapshot, cx, cy, cz) <= prefetchSq) {
                    this.candidates.add(e);
                    nativeCandidates.offer(e, e.snapshot.sx(), e.snapshot.sz());
                    if (!e.baked && !this.baking.contains(key)) this.bakeQueue.add(e);
                }
            }
        });
        for (var it = this.residentMeshes.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (distanceSq(e.snapshot, cx, cy, cz) > evictSq) { e.closeMesh(); it.remove(); }
        }
        this.lastBucketX = bx; this.lastBucketZ = bz;
        this.lastRefreshX = ix; this.lastRefreshY = iy; this.lastRefreshZ = iz;
        this.lastCandidateDistance = maxDist; this.lastCandidateRadius = radius;
        this.candidatesDirty = false;
    }

    private void scheduleBakes(double cx, double cy, double cz, double prefetchSq) {
        for (int checks = Math.min(32, this.bakeQueue.size()); this.baking.size() < MAX_BAKES_IN_FLIGHT && checks-- > 0 && !this.bakeQueue.isEmpty(); ) {
            Entry entry = this.bakeQueue.removeFirst();
            long key = Ae2Store.key(entry.snapshot.sx(), entry.snapshot.sy(), entry.snapshot.sz());
            if (this.sections.get(key) != entry || entry.baked || this.baking.contains(key)
                    || distanceSq(entry.snapshot, cx, cy, cz) > prefetchSq) continue;
            if (entry.failures > 2) continue;
            if (entry.failures != 0 && bakeTick < entry.retryTick) {
                this.bakeQueue.add(entry);
                continue;
            }
            float[] whiteUv = resolveWhiteUv();
            if (whiteUv == null) {
                this.bakeQueue.add(entry);
                break;
            }
            Ae2Compat.SectionSnapshot snap = entry.snapshot;
            FacadeVisual[] facades = resolveFacades(snap.facadePalette(), whiteUv);
            SpriteVisual[] parts = resolveParts(snap.partPalette());
            SpriteVisual[] cables = resolveCables(snap, whiteUv);
            int gen = this.worldGeneration;
            int revision = entry.revision;
            this.baking.add(key);
            this.bakeExecutor.execute(() -> {
                var center = candidateCenter;
                if (gen != worldGeneration || revision != entry.revision
                        || distanceSq(snap, center.x, center.y, center.z) > prefetchSq) {
                    completedBakes.add(new BakeResult(key, gen, null, false, null));
                    return;
                }
                DistantMeshBuilder.CpuMesh mesh = null;
                boolean failed = true;
                try {
                    mesh = bakeMesh(snap, whiteUv, facades, parts, cables, this.bakerGrid);
                    failed = false;
                } catch (RuntimeException | LinkageError t) {
                    Logger.error("Baking AE2 cable LOD section " + snap.sx() + "," + snap.sy() + "," + snap.sz(), t);
                } finally {
                    this.completedBakes.add(new BakeResult(key, gen, snap, failed, mesh));
                }
            });
        }
    }

    private long prepareUpload(BakeResult r) {
        Entry entry = sections.get(r.key);
        var mc = Minecraft.getInstance();
        var center = mc.gameRenderer.getMainCamera().getPosition();
        boolean nearby = entry != null && mc.level == level && VoxyConfig.CONFIG.isRenderingEnabled()
                && VoxyConfig.CONFIG.distantAe2Cables && distanceSq(entry.snapshot, center.x, center.y, center.z) <= uploadRadiusSq;
        if (!nearby || r.generation != worldGeneration || entry.snapshot != r.snapshot) {
            baking.remove(r.key);
            if (r.mesh != null) r.mesh.free();
            if (nearby && !entry.baked) bakeQueue.add(entry);
            return -1;
        }
        if (r.failed) {
            baking.remove(r.key);
            retry(entry);
            return -1;
        }
        return r.mesh == null ? 0 : r.mesh.byteSize();
    }

    private void upload(BakeResult r) {
        baking.remove(r.key);
        Entry entry = sections.get(r.key);
        DistantMesh replacement;
        try {
            replacement = DistantMeshBuilder.uploadStatic(r.mesh);
        } catch (RuntimeException error) {
            Logger.error("Uploading AE2 LOD section", error);
            retry(entry);
            return;
        }
        entry.closeMesh();
        entry.failures = 0;
        entry.mesh = replacement;
        entry.baked = true;
        if (entry.mesh != null) this.residentMeshes.add(entry);
        else this.residentMeshes.remove(entry);
    }

    private void retry(Entry entry) {
        if (++entry.failures > 2) return;
        entry.retryTick = bakeTick + 20L * entry.failures;
        bakeQueue.add(entry);
    }

    private void pauseBakes() {
        if (bakingEnabled) {
            bakingEnabled = false;
            worldGeneration++;
            candidatesDirty = true;
            bakeQueue.clear();
        }
        discardCompletedBakes();
    }

    private void discardCompletedBakes() {
        uploads.reset();
        this.candidatesDirty = true;
        for (BakeResult r; (r = this.completedBakes.poll()) != null; ) {
            this.baking.remove(r.key);
            if (r.mesh != null) r.mesh.free();
        }
    }

    // ---- 材质解析（仅主线程调用） -------------------------------------

    private float[] resolveWhiteUv() {
        if (this.cachedWhiteUv != null) return this.cachedWhiteUv;
        var mc = Minecraft.getInstance();
        var atlas = mc != null && mc.getModelManager() != null ? mc.getModelManager().getAtlas(InventoryMenu.BLOCK_ATLAS) : null;
        if (atlas == null) return null;
        TextureAtlasSprite spr = atlas.getSprite(ResourceLocation.withDefaultNamespace("block/white_concrete"));
        if (spr == null || spr.contents().name().getPath().contains("missingno")) {
            spr = atlas.getSprite(ResourceLocation.withDefaultNamespace("block/snow"));
        }
        if (spr == null) return null;
        float u = (spr.getU0() + spr.getU1()) * 0.5f, v = (spr.getV0() + spr.getV1()) * 0.5f;
        return this.cachedWhiteUv = new float[]{u, v, u, v};
    }

    private FacadeVisual[] resolveFacades(List<BlockState> palette, float[] whiteUv) {
        if (palette.isEmpty()) return null;
        var out = new FacadeVisual[palette.size()];
        for (int i = 0; i < palette.size(); i++) {
            BlockState s = palette.get(i);
            FacadeVisual cached = this.facadeCache.get(s);
            if (cached == null) {
                cached = buildFacadeVisual(s, whiteUv);
                this.facadeCache.put(s, cached);
            }
            out[i] = cached;
        }
        return out;
    }

    private SpriteVisual[] resolveParts(List<Item> palette) {
        if (palette.isEmpty()) return null;
        var out = new SpriteVisual[palette.size()];
        for (int i = 0; i < palette.size(); i++) {
            Item item = palette.get(i);
            SpriteVisual cached = this.partCache.get(item);
            if (cached == null && !this.partCache.containsKey(item)) {
                cached = buildItemSprite(item, 0xFFFFFF);
                this.partCache.put(item, cached);
            }
            out[i] = cached;
        }
        return out;
    }

    private SpriteVisual[] resolveCables(Ae2Compat.SectionSnapshot snap, float[] whiteUv) {
        var out = new SpriteVisual[6 * 17];
        for (var e : snap.entries()) {
            byte t = e.cableType();
            if (t <= Ae2Compat.CABLE_NONE || t > Ae2Compat.CABLE_DENSE_SMART) continue;
            int c = Math.clamp(e.colorId() & 0xFF, 0, 16), k = t * 17 + c;
            if (out[k] != null) continue;
            SpriteVisual cached = this.cableCache[k];
            if (cached == null) {
                cached = buildCableVisual(t, (byte) c, e.colorRgb(), whiteUv);
                this.cableCache[k] = cached;
            }
            out[k] = cached;
        }
        return out;
    }

    private SpriteVisual buildCableVisual(byte cableType, byte colorId, int fallbackRgb, float[] whiteUv) {
        var mc = Minecraft.getInstance();
        String colorName = Ae2Compat.colorName(colorId);
        String dir = switch (cableType) {
            case Ae2Compat.CABLE_GLASS -> "glass";
            case Ae2Compat.CABLE_COVERED -> "covered";
            case Ae2Compat.CABLE_SMART -> "smart";
            case Ae2Compat.CABLE_DENSE_COVERED -> "dense_covered";
            case Ae2Compat.CABLE_DENSE_SMART -> "dense_smart";
            default -> null;
        };
        if (dir != null && mc != null && mc.getModelManager() != null) {
            var atlas = mc.getModelManager().getAtlas(InventoryMenu.BLOCK_ATLAS);
            if (atlas != null) {
                for (String c : colorId == Ae2Compat.COLOR_FLUIX ? new String[]{"transparent", "fluix"} : new String[]{colorName}) {
                    TextureAtlasSprite s = atlas.getSprite(ResourceLocation.fromNamespaceAndPath("ae2", "part/cable/" + dir + "/" + c));
                    if (s != null && !s.contents().name().getPath().contains("missingno")) {
                        return new SpriteVisual(s.getU0(), s.getV0(), s.getU1(), s.getV1(), 0xFFFFFF);
                    }
                }
            }
        }
        String suffix = switch (cableType) {
            case Ae2Compat.CABLE_GLASS -> "glass_cable";
            case Ae2Compat.CABLE_COVERED -> "covered_cable";
            case Ae2Compat.CABLE_SMART -> "smart_cable";
            case Ae2Compat.CABLE_DENSE_COVERED -> "covered_dense_cable";
            case Ae2Compat.CABLE_DENSE_SMART -> "smart_dense_cable";
            default -> null;
        };
        if (suffix != null) {
            Item item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.fromNamespaceAndPath("ae2", colorName + "_" + suffix)).orElse(null);
            SpriteVisual itemVis = buildItemSprite(item, cableTint(cableType, fallbackRgb));
            if (itemVis != null) return itemVis;
        }
        return new SpriteVisual(whiteUv[0], whiteUv[1], whiteUv[2], whiteUv[3], cableTint(cableType, fallbackRgb));
    }

    private SpriteVisual buildItemSprite(Item item, int tintIfTinted) {
        var mc = Minecraft.getInstance();
        if (item == null || item == Items.AIR || mc == null || mc.getItemRenderer() == null) return null;
        BakedModel model = mc.getItemRenderer().getModel(new ItemStack(item), null, null, 0);
        var random = RandomSource.create(42);
        for (Direction dir : PART_SEARCH_DIRS) {
            var q = firstValidQuad(model, null, dir, random, null);
            if (q != null) return new SpriteVisual(q.getSprite().getU0(), q.getSprite().getV0(),
                    q.getSprite().getU1(), q.getSprite().getV1(), q.getTintIndex() >= 0 ? tintIfTinted : 0xFFFFFF);
        }
        var q = firstValidQuad(model, null, null, random, null);
        return q == null ? null : new SpriteVisual(q.getSprite().getU0(), q.getSprite().getV0(),
                q.getSprite().getU1(), q.getSprite().getV1(), q.getTintIndex() >= 0 ? tintIfTinted : 0xFFFFFF);
    }

    private FacadeVisual buildFacadeVisual(BlockState state, float[] whiteUv) {
        var mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        var random = RandomSource.create(42);
        float[] uvs = new float[24];
        int[] tints = new int[6];
        float fbU0 = whiteUv[0], fbV0 = whiteUv[1], fbU1 = whiteUv[2], fbV1 = whiteUv[3];
        int fbTint = 0xFFFFFF;
        boolean hasFb = false;

        for (Direction dir : DIRECTIONS) {
            int d = dir.get3DDataValue();
            net.minecraft.client.renderer.block.model.BakedQuad chosen = null;
            for (RenderType layer : model.getRenderTypes(state, random, ModelData.EMPTY)) {
                chosen = firstValidQuad(model, state, dir, random, layer);
                if (chosen == null) chosen = firstValidQuad(model, state, null, random, layer);
                if (chosen != null) break;
            }
            if (chosen != null) {
                var spr = chosen.getSprite();
                int off = d * 4;
                uvs[off] = spr.getU0(); uvs[off + 1] = spr.getV0(); uvs[off + 2] = spr.getU1(); uvs[off + 3] = spr.getV1();
                int tint = 0xFFFFFF;
                if (chosen.getTintIndex() >= 0 && mc.getBlockColors() != null) {
                    int c = mc.getBlockColors().getColor(state, mc.level, BlockPos.ZERO, chosen.getTintIndex());
                    if (c != -1) tint = c & 0xFFFFFF;
                }
                tints[d] = tint;
                if (!hasFb) { fbU0 = uvs[off]; fbV0 = uvs[off + 1]; fbU1 = uvs[off + 2]; fbV1 = uvs[off + 3]; fbTint = tint; hasFb = true; }
            } else {
                tints[d] = -1;
            }
        }
        for (int d = 0; d < 6; d++) {
            if (tints[d] == -1) {
                int off = d * 4;
                uvs[off] = fbU0; uvs[off + 1] = fbV0; uvs[off + 2] = fbU1; uvs[off + 3] = fbV1;
                tints[d] = fbTint;
            }
        }
        return new FacadeVisual(uvs, tints);
    }

    private static net.minecraft.client.renderer.block.model.BakedQuad firstValidQuad(
            BakedModel model, BlockState state, Direction dir, RandomSource random, RenderType layer) {
        random.setSeed(42);
        var quads = model.getQuads(state, dir, random, ModelData.EMPTY, layer);
        if (quads.isEmpty()) return null;
        var q = quads.get(0);
        return q.getSprite().contents().name().getPath().contains("missingno") ? null : q;
    }

    // ---- 异步几何烘焙与直线合并（纯后台线程，零额外堆分配） ----------

    private static DistantMeshBuilder.CpuMesh bakeMesh(Ae2Compat.SectionSnapshot snap, float[] whiteUv,
                                                       FacadeVisual[] facades, SpriteVisual[] parts,
                                                       SpriteVisual[] cables, short[] grid) {
        List<Ae2Compat.CableEntry> entries = snap.entries();
        if (entries.isEmpty()) return null;

        int n = entries.size();
        for (int i = 0; i < n; i++) grid[entries.get(i).localIndex()] = (short) i;

        boolean[] merged = new boolean[n];
        DistantMeshBuilder builder = new DistantMeshBuilder(true);
        try {
            mergeAxisRuns(builder, entries, grid, merged, whiteUv, cables, 0, 1);
            mergeAxisRuns(builder, entries, grid, merged, whiteUv, cables, 1, 16);
            mergeAxisRuns(builder, entries, grid, merged, whiteUv, cables, 2, 256);

            for (int i = 0; i < n; i++) {
                Ae2Compat.CableEntry e = entries.get(i);
                int idx = e.localIndex(), lx = idx & 15, lz = (idx >>> 4) & 15, ly = (idx >>> 8) & 15;
                int sky = (e.light() >>> 4) & 15, block = e.light() & 15;
                if (!merged[i] && e.cableType() != Ae2Compat.CABLE_NONE) emitCableNode(builder, lx, ly, lz, e, sky, block, whiteUv, cables);
                if (e.parts() != 0) emitParts(builder, lx, ly, lz, e, sky, block, whiteUv, parts);
                if (e.facadeMask() != 0 && e.facades() != null && facades != null) emitFacades(builder, lx, ly, lz, e, sky, block, facades);
            }
            return builder.assemble();
        } catch (Throwable t) {
            builder.discard();
            throw t;
        } finally {
            for (int i = 0; i < n; i++) grid[entries.get(i).localIndex()] = -1;
        }
    }

    private static void mergeAxisRuns(DistantMeshBuilder builder, List<Ae2Compat.CableEntry> entries,
                                      short[] grid, boolean[] merged, float[] whiteUv, SpriteVisual[] cables, int axis, int step) {
        int dirNeg = 1 << (axis == 0 ? Direction.WEST : axis == 1 ? Direction.NORTH : Direction.DOWN).get3DDataValue();
        int dirPos = 1 << (axis == 0 ? Direction.EAST : axis == 1 ? Direction.SOUTH : Direction.UP).get3DDataValue();
        int axisMask = dirNeg | dirPos;

        for (int i = 0; i < entries.size(); i++) {
            if (merged[i]) continue;
            Ae2Compat.CableEntry start = entries.get(i);
            if (!isStraightMergeable(start, axisMask)) continue;
            int idx = start.localIndex();
            int coord = axis == 0 ? (idx & 15) : axis == 1 ? ((idx >>> 4) & 15) : ((idx >>> 8) & 15);
            if (coord > 0) {
                short prev = grid[idx - step];
                if (prev >= 0 && !merged[prev] && canMergePair(start, entries.get(prev), axisMask)) continue;
            }

            int end = coord, curIdx = idx;
            while (end < 15 && (end - coord + 1) < MAX_RUN_LENGTH) {
                short nextIdx = grid[curIdx + step];
                if (nextIdx < 0 || merged[nextIdx] || !canMergePair(start, entries.get(nextIdx), axisMask)) break;
                if ((entries.get(grid[curIdx]).connections() & dirPos) == 0
                        || (entries.get(nextIdx).connections() & dirNeg) == 0) break;
                end++;
                curIdx += step;
            }

            int len = end - coord + 1;
            if (len < 2 && (start.connections() & axisMask) != axisMask) continue;
            for (int c = coord, p = idx; c <= end; c++, p += step) merged[grid[p]] = true;

            int lx = idx & 15, lz = (idx >>> 4) & 15, ly = (idx >>> 8) & 15;
            float half = cableHalfWidth(start.cableType());
            float minStart = (start.connections() & dirNeg) != 0 ? 0.0f : 0.5f - half;
            float maxEnd = (entries.get(grid[curIdx]).connections() & dirPos) != 0 ? (float) len : (len - 0.5f + half);
            float x0 = lx + 0.5f - half, y0 = ly + 0.5f - half, z0 = lz + 0.5f - half;
            float x1 = lx + 0.5f + half, y1 = ly + 0.5f + half, z1 = lz + 0.5f + half;
            if (axis == 0) { x0 = lx + minStart; x1 = lx + maxEnd; }
            else if (axis == 1) { z0 = lz + minStart; z1 = lz + maxEnd; }
            else { y0 = ly + minStart; y1 = ly + maxEnd; }

            SpriteVisual v = lookupCableVisual(start, cables);
            int sky = (start.light() >>> 4) & 15, block = start.light() & 15;
            if (v != null) emitBox(builder, x0, y0, z0, x1, y1, z1, v.u0, v.v0, v.u1, v.v1, sky, block, v.tintRgb);
            else emitBox(builder, x0, y0, z0, x1, y1, z1, whiteUv[0], whiteUv[1], whiteUv[2], whiteUv[3],
                    sky, block, cableTint(start.cableType(), start.colorRgb()));
        }
    }

    private static boolean isStraightMergeable(Ae2Compat.CableEntry e, int axisMask) {
        return e.cableType() != Ae2Compat.CABLE_NONE && e.parts() == 0 && e.facadeMask() == 0
                && (e.connections() & ~axisMask) == 0 && (e.connections() & axisMask) != 0;
    }

    private static boolean canMergePair(Ae2Compat.CableEntry a, Ae2Compat.CableEntry b, int axisMask) {
        return isStraightMergeable(b, axisMask) && a.cableType() == b.cableType()
                && a.colorRgb() == b.colorRgb() && a.light() == b.light();
    }

    private static void emitCableNode(DistantMeshBuilder builder, int lx, int ly, int lz, Ae2Compat.CableEntry e,
                                      int sky, int block, float[] whiteUv, SpriteVisual[] cables) {
        float half = cableHalfWidth(e.cableType());
        float cx = lx + 0.5f, cy = ly + 0.5f, cz = lz + 0.5f;
        SpriteVisual v = lookupCableVisual(e, cables);
        float u0 = v != null ? v.u0 : whiteUv[0], v0 = v != null ? v.v0 : whiteUv[1];
        float u1 = v != null ? v.u1 : whiteUv[2], v1 = v != null ? v.v1 : whiteUv[3];
        int tint = v != null ? v.tintRgb : cableTint(e.cableType(), e.colorRgb());
        emitBox(builder, cx - half, cy - half, cz - half, cx + half, cy + half, cz + half, u0, v0, u1, v1, sky, block, tint);

        int conn = e.connections() & 0x3F, fac = e.facadeMask() & 0x3F;
        for (Direction dir : DIRECTIONS) {
            int bit = 1 << dir.get3DDataValue();
            if ((conn & bit) == 0 || (fac & bit) != 0) continue;
            float x0 = cx - half, y0 = cy - half, z0 = cz - half, x1 = cx + half, y1 = cy + half, z1 = cz + half;
            switch (dir) {
                case DOWN -> { y0 = ly; y1 = cy - half; }
                case UP -> { y0 = cy + half; y1 = ly + 1.0f; }
                case NORTH -> { z0 = lz; z1 = cz - half; }
                case SOUTH -> { z0 = cz + half; z1 = lz + 1.0f; }
                case WEST -> { x0 = lx; x1 = cx - half; }
                case EAST -> { x0 = cx + half; x1 = lx + 1.0f; }
            }
            emitBox(builder, x0, y0, z0, x1, y1, z1, u0, v0, u1, v1, sky, block, tint);
        }
    }

    private static SpriteVisual lookupCableVisual(Ae2Compat.CableEntry e, SpriteVisual[] cables) {
        if (cables == null) return null;
        int key = e.cableType() * 17 + Math.clamp(e.colorId() & 0xFF, 0, 16);
        return key >= 0 && key < cables.length ? cables[key] : null;
    }

    private static void emitParts(DistantMeshBuilder builder, int lx, int ly, int lz, Ae2Compat.CableEntry e,
                                  int sky, int block, float[] whiteUv, SpriteVisual[] parts) {
        int mask = e.parts() & 0x3F, fac = e.facadeMask() & 0x3F;
        short[] partItems = e.partItems();
        int fallbackColor = blendRgb(0x3E434D, e.colorRgb(), 0.25f);
        for (Direction dir : DIRECTIONS) {
            int d = dir.get3DDataValue();
            if ((mask & (1 << d)) == 0 || (fac & (1 << d)) != 0) continue;
            float x0 = lx + 0.1875f, y0 = ly + 0.1875f, z0 = lz + 0.1875f;
            float x1 = lx + 0.8125f, y1 = ly + 0.8125f, z1 = lz + 0.8125f;
            switch (dir) {
                case DOWN -> { y0 = ly; y1 = ly + 0.125f; }
                case UP -> { y0 = ly + 0.875f; y1 = ly + 1.0f; }
                case NORTH -> { z0 = lz; z1 = lz + 0.125f; }
                case SOUTH -> { z0 = lz + 0.875f; z1 = lz + 1.0f; }
                case WEST -> { x0 = lx; x1 = lx + 0.125f; }
                case EAST -> { x0 = lx + 0.875f; x1 = lx + 1.0f; }
            }
            SpriteVisual pv = parts != null && partItems != null && partItems[d] >= 0 && partItems[d] < parts.length
                    ? parts[partItems[d]] : null;
            if (pv != null) emitBox(builder, x0, y0, z0, x1, y1, z1, pv.u0, pv.v0, pv.u1, pv.v1, sky, block, pv.tintRgb);
            else emitBox(builder, x0, y0, z0, x1, y1, z1, whiteUv[0], whiteUv[1], whiteUv[2], whiteUv[3], sky, block, fallbackColor);
        }
    }

    private static void emitFacades(DistantMeshBuilder builder, int lx, int ly, int lz,
                                    Ae2Compat.CableEntry e, int sky, int block, FacadeVisual[] visuals) {
        int fac = e.facadeMask() & 0x3F;
        short[] indices = e.facades();
        for (Direction dir : DIRECTIONS) {
            int d = dir.get3DDataValue();
            if ((fac & (1 << d)) == 0) continue;
            int pi = indices[d] & 0xFFFF;
            if (pi >= visuals.length) continue;
            FacadeVisual v = visuals[pi];
            float x0 = lx, y0 = ly, z0 = lz, x1 = lx + 1.0f, y1 = ly + 1.0f, z1 = lz + 1.0f;
            switch (dir) {
                case DOWN -> y1 = ly + 0.125f;
                case UP -> y0 = ly + 0.875f;
                case NORTH -> z1 = lz + 0.125f;
                case SOUTH -> z0 = lz + 0.875f;
                case WEST -> x1 = lx + 0.125f;
                case EAST -> x0 = lx + 0.875f;
            }
            float[] u = v.uvs; int[] t = v.tints;
            emitQuad(builder, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, u[0], u[1], u[2], u[3], sky, block, 0, t[0]);
            emitQuad(builder, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, u[4], u[5], u[6], u[7], sky, block, 1, t[1]);
            emitQuad(builder, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, u[8], u[9], u[10], u[11], sky, block, 2, t[2]);
            emitQuad(builder, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, u[12], u[13], u[14], u[15], sky, block, 3, t[3]);
            emitQuad(builder, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, u[16], u[17], u[18], u[19], sky, block, 4, t[4]);
            emitQuad(builder, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, u[20], u[21], u[22], u[23], sky, block, 5, t[5]);
        }
    }

    private static float cableHalfWidth(byte cableType) {
        return switch (cableType) {
            case Ae2Compat.CABLE_GLASS -> 2.0f / 16.0f;
            case Ae2Compat.CABLE_DENSE_COVERED, Ae2Compat.CABLE_DENSE_SMART -> 5.0f / 16.0f;
            default -> 3.0f / 16.0f;
        };
    }

    private static int cableTint(byte cableType, int colorRgb) {
        return switch (cableType) {
            case Ae2Compat.CABLE_GLASS -> blendRgb(colorRgb, 0xFFFFFF, 0.30f);
            case Ae2Compat.CABLE_SMART, Ae2Compat.CABLE_DENSE_SMART -> blendRgb(colorRgb, 0xFFFFFF, 0.10f);
            default -> colorRgb;
        };
    }

    private static int blendRgb(int a, int b, float t) {
        int ar = (a >>> 16) & 255, ag = (a >>> 8) & 255, ab = a & 255;
        int br = (b >>> 16) & 255, bg = (b >>> 8) & 255, bb = b & 255;
        return (Math.clamp(Math.round(ar + (br - ar) * t), 0, 255) << 16)
                | (Math.clamp(Math.round(ag + (bg - ag) * t), 0, 255) << 8)
                | Math.clamp(Math.round(ab + (bb - ab) * t), 0, 255);
    }

    private static void emitBox(DistantMeshBuilder b, float x0, float y0, float z0, float x1, float y1, float z1,
                                float u0, float v0, float u1, float v1, int sky, int block, int color) {
        emitQuad(b, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, u0, v0, u1, v1, sky, block, 0, color);
        emitQuad(b, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, u0, v0, u1, v1, sky, block, 1, color);
        emitQuad(b, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, u0, v0, u1, v1, sky, block, 2, color);
        emitQuad(b, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, u0, v0, u1, v1, sky, block, 3, color);
        emitQuad(b, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, u0, v0, u1, v1, sky, block, 4, color);
        emitQuad(b, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, u0, v0, u1, v1, sky, block, 5, color);
    }

    private static void emitQuad(DistantMeshBuilder b, float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2, float x3, float y3, float z3,
                                 float u0, float v0, float u1, float v1, int sky, int block, int dirIdx, int color) {
        float shade = SHADE_BY_DIR[dirIdx];
        b.rawVertex(x0, y0, z0, u0, v1, sky, block, shade, dirIdx, color);
        b.rawVertex(x1, y1, z1, u1, v1, sky, block, shade, dirIdx, color);
        b.rawVertex(x2, y2, z2, u1, v0, sky, block, shade, dirIdx, color);
        b.rawVertex(x3, y3, z3, u0, v0, sky, block, shade, dirIdx, color);
    }

    private static long bucketKey(int sx, int sz) {
        return (((long) Math.floorDiv(sx, 1 << BUCKET_SHIFT)) << 32)
                | (Math.floorDiv(sz, 1 << BUCKET_SHIFT) & 0xFFFFFFFFL);
    }

    private static double distanceSq(Ae2Compat.SectionSnapshot s, double cx, double cy, double cz) {
        double dx = s.sx() * 16.0 + 8.0 - cx, dy = s.sy() * 16.0 + 8.0 - cy, dz = s.sz() * 16.0 + 8.0 - cz;
        return dx * dx + dy * dy + dz * dz;
    }

    private void clearMeshes() {
        this.worldGeneration++;
        this.bakeQueue.clear();
        discardCompletedBakes();
        for (Entry e : this.sections.values()) e.closeMesh();
        this.sections.clear(); this.spatialBuckets.clear();
        nativeCandidates.clear();
        this.candidates.clear(); this.residentMeshes.clear();
        this.candidatesDirty = true;
    }

    private record Update(SectionStorage storage, Ae2Compat.SectionSnapshot snapshot) {}
    private record FacadeVisual(float[] uvs, int[] tints) {}
    private record SpriteVisual(float u0, float v0, float u1, float v1, int tintRgb) {}
    // 取消的任务只归还在途名额，空快照不会触发失败重试。
    private record BakeResult(long key, int generation, Ae2Compat.SectionSnapshot snapshot, boolean failed, DistantMeshBuilder.CpuMesh mesh) {}

    private static final class Entry {
        volatile int revision;
        Ae2Compat.SectionSnapshot snapshot;
        DistantMesh mesh;
        int failures;
        long retryTick;
        boolean baked;
        Entry(Ae2Compat.SectionSnapshot snapshot) { this.snapshot = snapshot; }
        void closeMesh() { if (this.mesh != null) { this.mesh.free(); this.mesh = null; } this.baked = false; }
    }
}
