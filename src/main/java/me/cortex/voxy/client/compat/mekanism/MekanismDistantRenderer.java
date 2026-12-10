package me.cortex.voxy.client.compat.mekanism;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import me.cortex.voxy.client.compat.AuxiliaryTableLoader;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.SectionHandoff;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.compat.create.DistantVisibility;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.mekanism.MekanismCompat;
import me.cortex.voxy.commonImpl.compat.mekanism.MekanismStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

/**
 * 通用机械（Mekanism / Generators 等）特殊与大型机器的多级 LOD 远景渲染器。
 * 按 BlockState 缓存一次 CPU 顶点模板，支持方块 BakedModel 与 BER（如风力发电机）捕获，
 * 后台线程仅做平移合批与多级 LOD 生成，保持极低性能开销。
 */
public final class MekanismDistantRenderer implements LodPipelineHooks.Renderer {
    private static final int BUCKET_SHIFT = 3, BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int MAX_BAKES_IN_FLIGHT = 2, MAX_UPLOADS_PER_TICK = 2;
    private static final double CANDIDATE_PADDING = 64.0;
    private static final float[] SHADE_BY_DIR = {0.5f, 1.0f, 0.8f, 0.8f, 0.6f, 0.6f};
    private static volatile MekanismDistantRenderer active;

    private final ConcurrentLinkedQueue<Update> updates = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BakeResult> completedBakes = new ConcurrentLinkedQueue<>();
    private final Map<Long, Entry> sections = new HashMap<>();
    private final Map<Long, HashSet<Long>> spatialBuckets = new HashMap<>();
    private final ArrayList<Entry> candidates = new ArrayList<>();
    private final HashSet<Entry> residentMeshes = new HashSet<>();
    private final LinkedHashSet<Entry> bakeQueue = new LinkedHashSet<>();
    private final HashSet<Entry> queued = new HashSet<>();
    private final HashSet<Long> baking = new HashSet<>();
    private final Map<BlockState, ModelTemplate> templateCache = new HashMap<>();
    private final Map<ResourceLocation, SampledTexture> textureCache = new HashMap<>();
    private final Matrix4f transform = new Matrix4f();
    private final ExecutorService bakeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Voxy Mekanism baker");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private SectionStorage storage;
    private AuxiliaryTableLoader<MekanismCompat.SectionSnapshot> baseline;
    private ClientLevel level;
    private boolean storageLoaded, candidatesDirty = true;
    private float[] cachedWhiteUv;
    private int lastBucketX = Integer.MIN_VALUE, lastBucketZ = Integer.MIN_VALUE;
    private int lastRefreshX = Integer.MIN_VALUE, lastRefreshY = Integer.MIN_VALUE, lastRefreshZ = Integer.MIN_VALUE;
    private double lastCandidateDistance = -1;
    private int lastCandidateRadius = -1, worldGeneration, bakesInFlight;

    public MekanismDistantRenderer() { active = this; }

    public static void accept(SectionStorage storage, MekanismCompat.SectionSnapshot snapshot) {
        MekanismDistantRenderer r = active;
        if (r != null) r.updates.add(new Update(storage, snapshot));
    }

    @SubscribeEvent
    public void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        WorldEngine engine = mc.level == null ? null : WorldIdentifier.ofEngineNullable(mc.level);
        if (engine == null || !engine.isLive()) {
            cancelBaseline();
            discardCompletedBakes();
            return;
        }
        if (this.storage != engine.storage || this.level != mc.level) bindStorage(engine, mc.level);
        if (!this.storageLoaded && this.baseline == null) {
            this.baseline = new AuxiliaryTableLoader<>(engine, MekanismStore.TABLE,
                    (k, b) -> MekanismStore.decode(b), s -> s.entries().size() * 24L);
            this.baseline.start();
        }

        var cam = mc.gameRenderer.getMainCamera().getPosition();
        double maxDist = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantMekanismMachinesMaxChunks);
        double prefetchSq = (maxDist + CANDIDATE_PADDING) * (maxDist + CANDIDATE_PADDING);
        drainBaseline(256 - drainUpdates(this.baseline == null ? 256 : 192, cam, prefetchSq), cam, prefetchSq);
        if (!VoxyConfig.CONFIG.distantMekanismMachines) { discardCompletedBakes(); return; }
        refreshCandidates(cam.x, cam.y, cam.z, maxDist);
        uploadCompleted(cam.x, cam.y, cam.z, prefetchSq);
        scheduleBakes(cam.x, cam.y, cam.z, prefetchSq);
    }

    private void bindStorage(WorldEngine engine, ClientLevel level) {
        cancelBaseline();
        clearMeshes();
        this.level = level;
        this.storage = engine.storage;
        this.storageLoaded = false;
        this.baseline = new AuxiliaryTableLoader<>(engine, MekanismStore.TABLE,
                (k, b) -> MekanismStore.decode(b), s -> s.entries().size() * 24L);
        this.baseline.start();
    }

    @Override
    public void onResourceReload() {
        this.worldGeneration++;
        this.bakeQueue.clear();
        this.queued.clear();
        this.cachedWhiteUv = null;
        this.templateCache.clear();
        this.textureCache.clear();
        RenderTypeTexture.clear();
        for (Entry e : this.sections.values()) e.closeMesh();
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
        this.templateCache.clear();
        this.textureCache.clear();
        RenderTypeTexture.clear();
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.sections.isEmpty() || !VoxyConfig.CONFIG.isRenderingEnabled()
                || !VoxyConfig.CONFIG.distantMekanismMachines) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;
        pipeline.setupAndBindOpaque(viewport);

        double handoffSq = SectionHandoff.distanceSquared();
        double maxDist = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantMekanismMachinesMaxChunks);
        double maxDistSq = maxDist * maxDist;
        boolean bound = false, curved = false;
        var transform = this.transform;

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
                // 大型机器（如风力发电机）可伸出区段边界，可见性包围盒适度外扩。
                if (!DistantVisibility.isBoxVisible(viewport, ox - 4, oy - 2, oz - 4, ox + 20, oy + 22, oz + 20)) continue;
                if (!bound) {
                    DistantShaders.forPipeline(pipeline, false).bind();
                    DistantShaders.bindTextures();
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(depthFunc);
                    glDepthMask(true);
                    glDisable(GL_CULL_FACE);
                    glDisable(GL_BLEND);
                    bound = true;
                }
                float tdx = (float) (ox - viewport.cameraX), tdy = (float) (oy - viewport.cameraY), tdz = (float) (oz - viewport.cameraZ);
                DistantShaders.uploadTranslation(transform, viewport.MVP, tdx, tdy, tdz, curved);
                if (curved) transform.set(viewport.MVP).translate(tdx, tdy, tdz);
                mesh.drawThin(viewport, transform, ox, oy, oz);
            }
        } finally {
            if (bound) {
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
            if (this.baseline != null) this.baseline.markUpdated(MekanismStore.key(u.snapshot.sx(), u.snapshot.sy(), u.snapshot.sz()));
            applySnapshot(u.snapshot, cam, prefetchSq);
            n++;
        }
        return n;
    }

    private void applySnapshot(MekanismCompat.SectionSnapshot s, net.minecraft.world.phys.Vec3 cam, double prefetchSq) {
        long key = MekanismStore.key(s.sx(), s.sy(), s.sz());
        if (s.entries().isEmpty()) {
            Entry removed = this.sections.remove(key);
            if (removed != null) {
                var set = this.spatialBuckets.get(bucketKey(s.sx(), s.sz()));
                if (set != null && set.remove(key) && set.isEmpty()) this.spatialBuckets.remove(bucketKey(s.sx(), s.sz()));
                removed.closeMesh();
                this.residentMeshes.remove(removed);
                this.bakeQueue.remove(removed);
                this.queued.remove(removed);
                this.candidatesDirty = true;
            }
            return;
        }
        Entry existing = this.sections.get(key);
        if (existing == null) {
            existing = new Entry(s);
            this.sections.put(key, existing);
            this.spatialBuckets.computeIfAbsent(bucketKey(s.sx(), s.sz()), k -> new HashSet<>()).add(key);
            this.candidatesDirty = true;
        } else {
            existing.snapshot = s;
            existing.baked = false;
        }
        if (distanceSq(s, cam.x, cam.y, cam.z) <= prefetchSq && this.queued.add(existing)) this.bakeQueue.add(existing);
    }

    private void refreshCandidates(double cx, double cy, double cz, double maxDist) {
        int bx = Math.floorDiv((int) Math.floor(cx), BUCKET_BLOCKS);
        int bz = Math.floorDiv((int) Math.floor(cz), BUCKET_BLOCKS);
        int ix = (int) Math.floor(cx), iy = (int) Math.floor(cy), iz = (int) Math.floor(cz);
        int radius = (int) Math.ceil((maxDist + 24.0) / BUCKET_BLOCKS);
        if (!this.candidatesDirty && bx == this.lastBucketX && bz == this.lastBucketZ && radius == this.lastCandidateRadius
                && Math.abs(ix - this.lastRefreshX) < 16 && Math.abs(iy - this.lastRefreshY) < 16
                && Math.abs(iz - this.lastRefreshZ) < 16 && Math.abs(maxDist - this.lastCandidateDistance) < 1.0) return;

        this.candidates.clear();
        double prefetchSq = (maxDist + CANDIDATE_PADDING) * (maxDist + CANDIDATE_PADDING);
        double evictSq = (maxDist + CANDIDATE_PADDING * 2.0) * (maxDist + CANDIDATE_PADDING * 2.0);
        NearbyBuckets.forEach(this.spatialBuckets, bx, bz, radius, bucket -> {
            for (long key : bucket) {
                Entry e = this.sections.get(key);
                if (e != null && distanceSq(e.snapshot, cx, cy, cz) <= prefetchSq) {
                    this.candidates.add(e);
                    if (!e.baked && !this.baking.contains(key) && this.queued.add(e)) this.bakeQueue.add(e);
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
        for (int checks = 32; this.bakesInFlight < MAX_BAKES_IN_FLIGHT && checks-- > 0 && !this.bakeQueue.isEmpty(); ) {
            Entry entry = this.bakeQueue.removeFirst();
            this.queued.remove(entry);
            long key = MekanismStore.key(entry.snapshot.sx(), entry.snapshot.sy(), entry.snapshot.sz());
            if (this.sections.get(key) != entry || entry.baked || this.baking.contains(key)
                    || distanceSq(entry.snapshot, cx, cy, cz) > prefetchSq) continue;
            float[] whiteUv = resolveWhiteUv();
            if (whiteUv == null) {
                if (this.queued.add(entry)) this.bakeQueue.add(entry);
                break;
            }
            MekanismCompat.SectionSnapshot snap = entry.snapshot;
            ModelTemplate[] templates = resolveTemplates(snap.statePalette(), whiteUv);
            int gen = this.worldGeneration;
            this.baking.add(key);
            this.bakesInFlight++;
            this.bakeExecutor.execute(() -> {
                DistantMeshBuilder.CpuMesh mesh = null;
                try {
                    mesh = bakeMesh(snap, templates);
                } catch (Throwable t) {
                    Logger.error("Baking Mekanism LOD section " + snap.sx() + "," + snap.sy() + "," + snap.sz(), t);
                }
                this.completedBakes.add(new BakeResult(key, gen, snap, mesh));
            });
        }
    }

    private void uploadCompleted(double cx, double cy, double cz, double prefetchSq) {
        int uploads = 0;
        for (BakeResult r; uploads < MAX_UPLOADS_PER_TICK && (r = this.completedBakes.poll()) != null; ) {
            this.bakesInFlight = Math.max(0, this.bakesInFlight - 1);
            this.baking.remove(r.key);
            Entry entry = this.sections.get(r.key);
            if (r.generation != this.worldGeneration || entry == null || entry.snapshot != r.snapshot
                    || distanceSq(entry.snapshot, cx, cy, cz) > prefetchSq) {
                if (r.mesh != null) r.mesh.free();
                continue;
            }
            entry.closeMesh();
            entry.mesh = DistantMeshBuilder.upload(r.mesh);
            entry.baked = true;
            if (entry.mesh != null) this.residentMeshes.add(entry);
            else this.residentMeshes.remove(entry);
            uploads++;
        }
    }

    private void discardCompletedBakes() {
        for (BakeResult r; (r = this.completedBakes.poll()) != null; ) {
            this.bakesInFlight = Math.max(0, this.bakesInFlight - 1);
            this.baking.remove(r.key);
            if (r.mesh != null) r.mesh.free();
        }
    }

    // ---- 模板构建（仅主线程调用，同 BlockState 仅捕获一次） --------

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

    private ModelTemplate[] resolveTemplates(List<BlockState> palette, float[] whiteUv) {
        var out = new ModelTemplate[palette.size()];
        for (int i = 0; i < palette.size(); i++) {
            BlockState s = palette.get(i);
            ModelTemplate cached = this.templateCache.get(s);
            if (cached == null && !this.templateCache.containsKey(s)) {
                cached = buildTemplate(s, whiteUv);
                this.templateCache.put(s, cached);
            }
            out[i] = cached;
        }
        return out;
    }

    private ModelTemplate buildTemplate(BlockState state, float[] whiteUv) {
        var mc = Minecraft.getInstance();
        if (mc == null) return ModelTemplate.EMPTY;
        var acc = new TemplateAccumulator();
        if (state.getRenderShape() != RenderShape.ENTITYBLOCK_ANIMATED) {
            appendBlockModel(mc, state, acc);
        }
        appendBlockEntityRenderer(mc, state, whiteUv, acc);
        if (acc.vertexCount == 0) {
            appendItemModel(mc, state, acc);
        }
        return acc.finish();
    }

    private static void appendBlockModel(Minecraft mc, BlockState state, TemplateAccumulator acc) {
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        var random = RandomSource.create(42);
        for (RenderType layer : model.getRenderTypes(state, random, ModelData.EMPTY)) {
            for (Direction dir : Direction.values()) {
                random.setSeed(42);
                emitQuads(mc, state, model.getQuads(state, dir, random, ModelData.EMPTY, layer), acc);
            }
            random.setSeed(42);
            emitQuads(mc, state, model.getQuads(state, null, random, ModelData.EMPTY, layer), acc);
        }
    }

    private static void appendItemModel(Minecraft mc, BlockState state, TemplateAccumulator acc) {
        Item item = state.getBlock().asItem();
        if (item == Items.AIR || mc.getItemRenderer() == null) return;
        BakedModel model = mc.getItemRenderer().getModel(new ItemStack(item), null, null, 0);
        var random = RandomSource.create(42);
        for (Direction dir : Direction.values()) {
            random.setSeed(42);
            emitQuads(mc, null, model.getQuads(null, dir, random, ModelData.EMPTY, null), acc);
        }
        random.setSeed(42);
        emitQuads(mc, null, model.getQuads(null, null, random, ModelData.EMPTY, null), acc);
    }

    private static void emitQuads(Minecraft mc, BlockState state, List<BakedQuad> quads, TemplateAccumulator acc) {
        for (BakedQuad q : quads) {
            if (q.getSprite().contents().name().getPath().contains("missingno")) continue;
            int tint = 0xFFFFFF;
            if (q.isTinted() && state != null && mc.getBlockColors() != null) {
                int c = mc.getBlockColors().getColor(state, mc.level, BlockPos.ZERO, q.getTintIndex());
                if (c != -1) tint = c & 0xFFFFFF;
            }
            int dirIdx = q.getDirection().get3DDataValue();
            float shade = q.isShade() ? SHADE_BY_DIR[dirIdx] : 1.0f;
            int[] vd = q.getVertices();
            int step = vd.length / 4;
            for (int v = 0; v < 4; v++) {
                int off = v * step;
                float x = Float.intBitsToFloat(vd[off]);
                float y = Float.intBitsToFloat(vd[off + 1]);
                float z = Float.intBitsToFloat(vd[off + 2]);
                float u = Float.intBitsToFloat(vd[off + 4]);
                float vt = Float.intBitsToFloat(vd[off + 5]);
                acc.add(x, y, z, u, vt, shade, (byte) dirIdx, tint);
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void appendBlockEntityRenderer(Minecraft mc, BlockState state, float[] whiteUv, TemplateAccumulator acc) {
        if (!(state.getBlock() instanceof EntityBlock eb)) return;
        BlockEntity be;
        try {
            be = eb.newBlockEntity(BlockPos.ZERO, state);
        } catch (Throwable ignored) {
            return;
        }
        if (be == null) return;
        if (mc.level != null) {
            try { be.setLevel(mc.level); } catch (Throwable ignored) {}
        }
        BlockEntityRenderer renderer = mc.getBlockEntityRenderDispatcher().getRenderer(be);
        if (renderer == null) return;

        var capture = new CaptureBufferSource(acc, whiteUv, this::sampleTexture);
        try {
            renderer.render(be, 0.0f, new PoseStack(), capture, LightTexture.pack(15, 15), OverlayTexture.NO_OVERLAY);
            capture.flushAll();
        } catch (Throwable ignored) {
            // 部分机器无完整服务端 NBT 时可能跳过部分子部件，已捕获的几何仍保留。
        }
    }

    private SampledTexture sampleTexture(ResourceLocation id) {
        if (id == null) return null;
        SampledTexture cached = this.textureCache.get(id);
        if (cached != null || this.textureCache.containsKey(id)) return cached;
        SampledTexture loaded = null;
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getResourceManager() != null) {
            var res = mc.getResourceManager().getResource(id);
            if (res.isPresent()) {
                try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
                    int w = img.getWidth(), h = img.getHeight();
                    int[] rgb = new int[w * h];
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int abgr = img.getPixelRGBA(x, y);
                            rgb[y * w + x] = ((abgr & 0xFF) << 16) | (((abgr >>> 8) & 0xFF) << 8) | ((abgr >>> 16) & 0xFF);
                        }
                    }
                    loaded = new SampledTexture(w, h, rgb);
                } catch (Throwable ignored) {}
            }
        }
        this.textureCache.put(id, loaded);
        return loaded;
    }

    // ---- 后台实例化合并（仅平移与注入光照） ---------------------------

    private static DistantMeshBuilder.CpuMesh bakeMesh(MekanismCompat.SectionSnapshot snap, ModelTemplate[] templates) {
        List<MekanismCompat.MachineEntry> entries = snap.entries();
        if (entries.isEmpty() || templates == null) return null;
        DistantMeshBuilder builder = new DistantMeshBuilder(true);
        try {
            for (MekanismCompat.MachineEntry e : entries) {
                int sIdx = e.stateIdx();
                if (sIdx < 0 || sIdx >= templates.length) continue;
                ModelTemplate tpl = templates[sIdx];
                if (tpl == null || tpl.vertexCount < 4) continue;
                int idx = e.localIndex();
                float lx = idx & 15, lz = (idx >>> 4) & 15, ly = (idx >>> 8) & 15;
                int sky = (e.light() >>> 4) & 15, block = e.light() & 15;
                for (int i = 0; i < tpl.vertexCount; i++) {
                    int p = i * 3, uvOff = i * 2;
                    builder.rawVertex(tpl.xyz[p] + lx, tpl.xyz[p + 1] + ly, tpl.xyz[p + 2] + lz,
                            tpl.uv[uvOff], tpl.uv[uvOff + 1], sky, block, tpl.shade[i], tpl.face[i], tpl.rgb[i]);
                }
            }
            return builder.assemble();
        } catch (Throwable t) {
            builder.discard();
            throw t;
        }
    }

    // ---- BER 顶点捕获器 ------------------------------------------------

    private interface TextureLookup { SampledTexture load(ResourceLocation id); }

    private static final class CaptureBufferSource implements MultiBufferSource {
        private final TemplateAccumulator acc;
        private final float[] whiteUv;
        private final TextureLookup texLookup;
        private final Map<RenderType, CaptureConsumer> consumers = new HashMap<>();

        CaptureBufferSource(TemplateAccumulator acc, float[] whiteUv, TextureLookup texLookup) {
            this.acc = acc; this.whiteUv = whiteUv; this.texLookup = texLookup;
        }

        @Override
        public VertexConsumer getBuffer(RenderType renderType) {
            return this.consumers.computeIfAbsent(renderType, rt -> {
                if (rt.mode() != VertexFormat.Mode.QUADS) return null;
                ResourceLocation tex = RenderTypeTexture.resolve(rt);
                boolean atlas = InventoryMenu.BLOCK_ATLAS.equals(tex);
                SampledTexture sampled = !atlas && tex != null ? this.texLookup.load(tex) : null;
                return new CaptureConsumer(this.acc, this.whiteUv, atlas, sampled);
            }) != null ? this.consumers.get(renderType) : NO_OP_CONSUMER;
        }

        void flushAll() {
            for (CaptureConsumer c : this.consumers.values()) if (c != null) c.flushPending();
        }
    }

    private static final class CaptureConsumer implements VertexConsumer {
        private final TemplateAccumulator acc;
        private final float[] whiteUv;
        private final boolean atlas;
        private final SampledTexture sampled;
        private final Vector3f normalScratch = new Vector3f();
        private boolean pending;
        private float x, y, z, u, v, nx, ny = 1, nz;
        private int rgb = 0xFFFFFF;

        CaptureConsumer(TemplateAccumulator acc, float[] whiteUv, boolean atlas, SampledTexture sampled) {
            this.acc = acc; this.whiteUv = whiteUv; this.atlas = atlas; this.sampled = sampled;
        }

        void flushPending() {
            if (!this.pending) return;
            int dirIdx;
            if (this.ny > 0.6f) dirIdx = 1;
            else if (this.ny < -0.6f) dirIdx = 0;
            else if (Math.abs(this.nz) > Math.abs(this.nx)) dirIdx = this.nz > 0 ? 3 : 2;
            else dirIdx = this.nx > 0 ? 5 : 4;

            float fu = this.atlas ? this.u : this.whiteUv[0];
            float fv = this.atlas ? this.v : this.whiteUv[1];
            int color = this.rgb;
            if (!this.atlas && this.sampled != null) {
                color = multiplyRgb(color, this.sampled.sample(this.u, this.v));
            }
            this.acc.add(this.x, this.y, this.z, fu, fv, SHADE_BY_DIR[dirIdx], (byte) dirIdx, color);
            this.pending = false;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            flushPending();
            this.x = x; this.y = y; this.z = z;
            this.u = 0; this.v = 0; this.nx = 0; this.ny = 1; this.nz = 0; this.rgb = 0xFFFFFF;
            this.pending = true;
            return this;
        }

        @Override public VertexConsumer setColor(int r, int g, int b, int a) {
            this.rgb = ((r & 255) << 16) | ((g & 255) << 8) | (b & 255);
            return this;
        }
        @Override public VertexConsumer setUv(float u, float v) { this.u = u; this.v = v; return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { this.nx = x; this.ny = y; this.nz = z; return this; }
        @Override public VertexConsumer setNormal(PoseStack.Pose pose, float x, float y, float z) {
            Vector3f n = pose.transformNormal(x, y, z, this.normalScratch);
            return setNormal(n.x, n.y, n.z);
        }
    }

    private static final VertexConsumer NO_OP_CONSUMER = new VertexConsumer() {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    };

    private static final class RenderTypeTexture {
        private static final Map<RenderType, Optional<ResourceLocation>> INSTANCE_CACHE = new HashMap<>();
        private static Field stateField, textureStateField;
        private static Method cutoutTextureMethod;
        private static boolean reflected;

        static void clear() { INSTANCE_CACHE.clear(); }

        static ResourceLocation resolve(RenderType rt) {
            Optional<ResourceLocation> cached = INSTANCE_CACHE.get(rt);
            if (cached != null) return cached.orElse(null);
            ResourceLocation found = reflect(rt);
            if (found == null) found = parseFromString(rt.toString());
            INSTANCE_CACHE.put(rt, Optional.ofNullable(found));
            return found;
        }

        private static ResourceLocation reflect(RenderType rt) {
            try {
                if (!reflected) {
                    reflected = true;
                    Class<?> comp = Class.forName("net.minecraft.client.renderer.RenderType$CompositeRenderType");
                    stateField = comp.getDeclaredField("state");
                    stateField.setAccessible(true);
                    Class<?> cs = Class.forName("net.minecraft.client.renderer.RenderType$CompositeState");
                    textureStateField = cs.getDeclaredField("textureState");
                    textureStateField.setAccessible(true);
                    cutoutTextureMethod = RenderStateShard.EmptyTextureStateShard.class.getDeclaredMethod("cutoutTexture");
                    cutoutTextureMethod.setAccessible(true);
                }
                if (stateField != null && stateField.getDeclaringClass().isInstance(rt)) {
                    Object state = stateField.get(rt);
                    Object texState = textureStateField.get(state);
                    if (texState instanceof RenderStateShard.EmptyTextureStateShard shard
                            && cutoutTextureMethod.invoke(shard) instanceof Optional<?> opt
                            && opt.isPresent() && opt.get() instanceof ResourceLocation rl) {
                        return rl;
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }

        private static ResourceLocation parseFromString(String s) {
            int idx = s.indexOf("texture[");
            if (idx < 0) return null;
            int start = idx + 8, end = s.indexOf(' ', start);
            if (end < 0) end = s.indexOf(']', start);
            return end > start ? ResourceLocation.tryParse(s.substring(start, end)) : null;
        }
    }

    private static int multiplyRgb(int a, int b) {
        int r = (((a >>> 16) & 255) * ((b >>> 16) & 255)) / 255;
        int g = (((a >>> 8) & 255) * ((b >>> 8) & 255)) / 255;
        int bl = ((a & 255) * (b & 255)) / 255;
        return (r << 16) | (g << 8) | bl;
    }

    private record SampledTexture(int width, int height, int[] rgb) {
        int sample(float u, float v) {
            float fu = u - (float) Math.floor(u), fv = v - (float) Math.floor(v);
            int px = Math.clamp((int) (fu * this.width), 0, this.width - 1);
            int py = Math.clamp((int) (fv * this.height), 0, this.height - 1);
            return this.rgb[py * this.width + px];
        }
    }

    private static final class TemplateAccumulator {
        float[] xyz = new float[192], uv = new float[128], shade = new float[64];
        byte[] face = new byte[64];
        int[] rgb = new int[64];
        int vertexCount;

        void add(float x, float y, float z, float u, float v, float s, byte f, int c) {
            if (this.vertexCount == this.face.length) {
                int next = this.face.length * 2;
                this.xyz = Arrays.copyOf(this.xyz, next * 3);
                this.uv = Arrays.copyOf(this.uv, next * 2);
                this.shade = Arrays.copyOf(this.shade, next);
                this.face = Arrays.copyOf(this.face, next);
                this.rgb = Arrays.copyOf(this.rgb, next);
            }
            int i = this.vertexCount++;
            this.xyz[i * 3] = x; this.xyz[i * 3 + 1] = y; this.xyz[i * 3 + 2] = z;
            this.uv[i * 2] = u; this.uv[i * 2 + 1] = v;
            this.shade[i] = s; this.face[i] = f; this.rgb[i] = c;
        }

        ModelTemplate finish() {
            int quads = this.vertexCount / 4;
            int vc = quads * 4;
            return vc == 0 ? ModelTemplate.EMPTY : new ModelTemplate(vc,
                    Arrays.copyOf(this.xyz, vc * 3), Arrays.copyOf(this.uv, vc * 2),
                    Arrays.copyOf(this.shade, vc), Arrays.copyOf(this.face, vc), Arrays.copyOf(this.rgb, vc));
        }
    }

    private record ModelTemplate(int vertexCount, float[] xyz, float[] uv, float[] shade, byte[] face, int[] rgb) {
        static final ModelTemplate EMPTY = new ModelTemplate(0, new float[0], new float[0], new float[0], new byte[0], new int[0]);
    }

    private static long bucketKey(int sx, int sz) {
        return (((long) Math.floorDiv(sx, 1 << BUCKET_SHIFT)) << 32)
                | (Math.floorDiv(sz, 1 << BUCKET_SHIFT) & 0xFFFFFFFFL);
    }

    private static double distanceSq(MekanismCompat.SectionSnapshot s, double cx, double cy, double cz) {
        double dx = s.sx() * 16.0 + 8.0 - cx, dy = s.sy() * 16.0 + 8.0 - cy, dz = s.sz() * 16.0 + 8.0 - cz;
        return dx * dx + dy * dy + dz * dz;
    }

    private void clearMeshes() {
        this.worldGeneration++;
        this.bakeQueue.clear(); this.queued.clear(); this.baking.clear(); this.bakesInFlight = 0;
        discardCompletedBakes();
        for (Entry e : this.sections.values()) e.closeMesh();
        this.sections.clear(); this.spatialBuckets.clear();
        this.candidates.clear(); this.residentMeshes.clear();
        this.candidatesDirty = true;
    }

    private record Update(SectionStorage storage, MekanismCompat.SectionSnapshot snapshot) {}
    private record BakeResult(long key, int generation, MekanismCompat.SectionSnapshot snapshot, DistantMeshBuilder.CpuMesh mesh) {}

    private static final class Entry {
        MekanismCompat.SectionSnapshot snapshot;
        DistantMesh mesh;
        boolean baked;
        Entry(MekanismCompat.SectionSnapshot snapshot) { this.snapshot = snapshot; }
        void closeMesh() { if (this.mesh != null) { this.mesh.free(); this.mesh = null; } this.baked = false; }
    }
}
