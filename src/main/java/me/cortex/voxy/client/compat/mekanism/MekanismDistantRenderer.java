package me.cortex.voxy.client.compat.mekanism;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.client.compat.MeshUploadBudget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import me.cortex.voxy.client.compat.AuxiliaryTableLoader;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NearbyBuckets;
import me.cortex.voxy.client.compat.SectionHandoff;
import me.cortex.voxy.client.compat.NativeDepthProtection;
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
import net.minecraft.core.registries.BuiltInRegistries;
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

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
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
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int BUCKET_SHIFT = 3, BUCKET_BLOCKS = 16 << BUCKET_SHIFT;
    private static final int MAX_BAKES_IN_FLIGHT = 2;
    private static final double CANDIDATE_PADDING = 64.0;
    private static final float DEG_PER_TICK_TO_RAD_PER_SEC = (float) (Math.PI / 9.0);
    private static final float[] SHADE_BY_DIR = {0.5f, 1.0f, 0.8f, 0.8f, 0.6f, 0.6f};
    private static volatile MekanismDistantRenderer active;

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
    private final Map<BlockState, ModelTemplate> templateCache = new HashMap<>();
    private final Map<ResourceLocation, SampledTexture> textureCache = new HashMap<>();
    private final DistantMesh.RotorBatch rotorBatch = new DistantMesh.RotorBatch();
    private final Matrix4f rotorModel = new Matrix4f();
    private final Matrix4f rotorTransform = new Matrix4f();
    private final ExecutorService bakeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Voxy Mekanism baker");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private SectionStorage storage;
    private AuxiliaryTableLoader<MekanismCompat.SectionSnapshot> baseline;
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
            pauseBakes();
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
        boolean enabled = VoxyConfig.CONFIG.isRenderingEnabled() && VoxyConfig.CONFIG.distantMekanismMachines;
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
        this.baseline = new AuxiliaryTableLoader<>(engine, MekanismStore.TABLE,
                (k, b) -> MekanismStore.decode(b), s -> s.entries().size() * 24L);
        this.baseline.start();
    }

    @Override
    public void onResourceReload() {
        this.worldGeneration++;
        this.bakeQueue.clear();
        this.cachedWhiteUv = null;
        freeTemplateRotors();
        this.templateCache.clear();
        this.textureCache.clear();
        RenderTypeTexture.clear();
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
        freeTemplateRotors();
        this.templateCache.clear();
        this.textureCache.clear();
        RenderTypeTexture.clear();
    }

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantMekanismMachines || level != Minecraft.getInstance().level) return;
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var entry = nativeCandidates.get(i);
            var s = entry.snapshot;
            if (!batch.section(s.sx(), s.sy(), s.sz(), entry.rotors != null)) continue;
            for (int k = 0; k < s.entries().size(); k++) {
                var machine = s.entries().get(k);
                var tpl = templateCache.get(s.statePalette().get(machine.stateIdx()));
                if (tpl != null && tpl.rotor != null) {
                    var r = tpl.rotor;
                    batch.model(machine.localIndex(), r.px, r.py, r.pz, r.hx, r.hy, r.hz);
                }
                if (tpl == null || tpl.bounds == null) {
                    batch.block(machine.localIndex());
                    continue;
                }
                var b = tpl.bounds;
                batch.model(machine.localIndex(), b.cx, b.cy, b.cz, b.hx, b.hy, b.hz);
            }
        }
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.residentMeshes.isEmpty() || this.candidates.isEmpty() || !VoxyConfig.CONFIG.isRenderingEnabled()
                || !VoxyConfig.CONFIG.distantMekanismMachines) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.level) return;
        pipeline.setupAndBindOpaque(viewport);

        double vanillaDist = Math.max(0.0, mc.options.getEffectiveRenderDistance() * 16.0 - 14.0);
        double vanillaDistSq = vanillaDist * vanillaDist;
        double maxDist = VoxyConfig.CONFIG.createRenderDistance(VoxyConfig.CONFIG.distantMekanismMachinesMaxChunks);
        double maxDistSq = maxDist * maxDist;
        int rotorMaxBlocks = VoxyConfig.CONFIG.distantMekanismRotorMaxBlocks;
        double rotorMaxSq = rotorMaxBlocks < 0 ? maxDistSq : (double) rotorMaxBlocks * rotorMaxBlocks;
        // 曲率会使叶片水平内收，平直包围盒可能误剔除边缘叶片。
        boolean cullRotors = VoxyConfig.CONFIG.earthCurveRatio < 50;
        double timeSec = rotorMaxBlocks != 0 ? (System.nanoTime() * 1.0e-9) : 0.0;
        boolean bound = false, curved = false;

        try {
            for (Entry entry : this.candidates) {
                DistantMesh mesh = entry.mesh;
                RotorInstance[] rotors = entry.rotors;
                if (mesh == null && rotors == null) continue;
                var s = entry.snapshot;
                double ox = s.sx() * 16.0, oy = s.sy() * 16.0, oz = s.sz() * 16.0;
                double dx = ox + 8.0 - viewport.cameraX, dy = oy + 8.0 - viewport.cameraY, dz = oz + 8.0 - viewport.cameraZ;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq > maxDistSq) continue;
                if (distSq < vanillaDistSq || SectionHandoff.vanillaOwns(s.sx(), s.sy(), s.sz())) continue;
                if (mesh != null && mesh.prepareAt(viewport, ox, oy, oz)) {
                    if (!bound) {
                        bindRendererState(pipeline, viewport, depthFunc);
                        curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                        bound = true;
                    }
                    pipeline.staticMeshes.submit(pipeline, viewport, mesh, curved);
                }
                if (rotors != null) {
                    boolean animate = rotorMaxBlocks != 0 && distSq <= rotorMaxSq;
                    for (RotorInstance r : rotors) {
                        float rdx = (float) (ox + r.wx - viewport.cameraX);
                        float rdy = (float) (oy + r.wy - viewport.cameraY);
                        float rdz = (float) (oz + r.wz - viewport.cameraZ);
                        var rotor = r.template;
                        if (cullRotors && !DistantVisibility.isBoxVisible(viewport,
                                ox + r.wx - rotor.hx, oy + r.wy - rotor.hy, oz + r.wz - rotor.hz,
                                ox + r.wx + rotor.hx, oy + r.wy + rotor.hy, oz + r.wz + rotor.hz)) continue;
                        float angle = animate ? (float) ((timeSec * r.radPerSec + r.phase) % (Math.PI * 2.0)) : r.phase;
                        this.rotorModel.translation(rdx, rdy, rdz).rotate(angle, rotor.ax, rotor.ay, rotor.az);
                        if (!bound) {
                            bindRendererState(pipeline, viewport, depthFunc);
                            curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                            bound = true;
                        }
                        if (!curved) {
                            rotorTransform.set(viewport.MVP).mul(rotorModel);
                            rotorBatch.submit(rotor.mesh, viewport, rotorTransform, ox + r.wx, oy + r.wy, oz + r.wz);
                            continue;
                        }
                        pipeline.staticMeshes.flush(pipeline, viewport);
                        DistantShaders.uploadModel(this.rotorTransform, viewport.MVP, this.rotorModel, curved);
                        this.rotorTransform.set(viewport.MVP).mul(this.rotorModel);
                        rotor.mesh.drawThin(viewport, this.rotorTransform, ox + r.wx, oy + r.wy, oz + r.wz);
                    }
                }
            }
            pipeline.staticMeshes.flush(pipeline, viewport);
            rotorBatch.flush();
        } finally {
            rotorBatch.reset();
            if (bound) {
                glUseProgram(0);
                glBindVertexArray(0);
                glEnable(GL_CULL_FACE);
                glStencilFunc(GL_EQUAL, 1, 0x1);
                glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            }
        }
    }

    private static void bindRendererState(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        DistantShaders.forPipeline(pipeline, false).bind();
        DistantShaders.bindTextures();
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(true);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_ALWAYS, 3, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
    }

    private void freeTemplateRotors() {
        for (ModelTemplate tpl : this.templateCache.values()) {
            if (tpl != null && tpl.rotor != null) tpl.rotor.mesh.free();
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
            long key = MekanismStore.key(entry.snapshot.sx(), entry.snapshot.sy(), entry.snapshot.sz());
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
            MekanismCompat.SectionSnapshot snap = entry.snapshot;
            ModelTemplate[] templates = resolveTemplates(snap.statePalette(), whiteUv);
            RotorInstance[] rotors = collectRotors(snap, templates);
            int gen = this.worldGeneration;
            int revision = entry.revision;
            this.baking.add(key);
            this.bakeExecutor.execute(() -> {
                var center = candidateCenter;
                if (gen != worldGeneration || revision != entry.revision
                        || distanceSq(snap, center.x, center.y, center.z) > prefetchSq) {
                    completedBakes.add(new BakeResult(key, gen, null, false, null, null));
                    return;
                }
                DistantMeshBuilder.CpuMesh mesh = null;
                boolean failed = true;
                try {
                    mesh = bakeMesh(snap, templates);
                    failed = false;
                } catch (RuntimeException | LinkageError t) {
                    Logger.error("Baking Mekanism LOD section " + snap.sx() + "," + snap.sy() + "," + snap.sz(), t);
                } finally {
                    this.completedBakes.add(new BakeResult(key, gen, snap, failed, mesh, rotors));
                }
            });
        }
    }

    private long prepareUpload(BakeResult r) {
        Entry entry = sections.get(r.key);
        var mc = Minecraft.getInstance();
        var center = mc.gameRenderer.getMainCamera().getPosition();
        boolean nearby = entry != null && mc.level == level && VoxyConfig.CONFIG.isRenderingEnabled()
                && VoxyConfig.CONFIG.distantMekanismMachines && distanceSq(entry.snapshot, center.x, center.y, center.z) <= uploadRadiusSq;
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
            Logger.error("Uploading Mekanism LOD section", error);
            retry(entry);
            return;
        }
        entry.closeMesh();
        entry.failures = 0;
        entry.mesh = replacement;
        entry.rotors = r.rotors;
        entry.baked = true;
        if (entry.mesh != null || entry.rotors != null) this.residentMeshes.add(entry);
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
        RotorTemplate rotor = appendBlockEntityRenderer(mc, state, whiteUv, acc);
        if (acc.vertexCount == 0 && rotor == null) {
            appendItemModel(mc, state, acc);
        }
        return acc.finish(rotor);
    }

    private static void appendBlockModel(Minecraft mc, BlockState state, TemplateAccumulator acc) {
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        var random = RandomSource.create(42);
        for (RenderType layer : model.getRenderTypes(state, random, ModelData.EMPTY)) {
            for (Direction dir : DIRECTIONS) {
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
        for (Direction dir : DIRECTIONS) {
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
    private RotorTemplate appendBlockEntityRenderer(Minecraft mc, BlockState state, float[] whiteUv, TemplateAccumulator acc) {
        if (!(state.getBlock() instanceof EntityBlock eb)) return null;
        BlockEntity be;
        try {
            be = eb.newBlockEntity(BlockPos.ZERO, state);
        } catch (Throwable ignored) {
            return null;
        }
        if (be == null) return null;
        if (mc.level != null) {
            try { be.setLevel(mc.level); } catch (Throwable ignored) {}
        }
        BlockEntityRenderer renderer = mc.getBlockEntityRenderDispatcher().getRenderer(be);
        if (renderer == null) return null;

        String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        Field angleField = path.contains("wind_generator") ? ANGLE_FIELD_CACHE.get(be.getClass()).orElse(null) : null;
        if (angleField != null) {
            RotorTemplate split = tryCaptureSplitWindGenerator(be, renderer, angleField, whiteUv, acc);
            if (split != null) return split;
        }

        var capture = new CaptureBufferSource(acc, whiteUv, this::sampleTexture);
        try {
            renderer.render(be, 0.0f, new PoseStack(), capture, LightTexture.pack(15, 15), OverlayTexture.NO_OVERLAY);
            capture.flushAll();
        } catch (Throwable ignored) {
            // 部分机器无完整服务端 NBT 时可能跳过部分子部件，已捕获的几何仍保留。
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private RotorTemplate tryCaptureSplitWindGenerator(BlockEntity be, BlockEntityRenderer renderer, Field angleField,
                                                       float[] whiteUv, TemplateAccumulator outStatic) {
        var pass0 = new TemplateAccumulator();
        var pass1 = new TemplateAccumulator();
        try {
            setAngleField(angleField, be, 0.0);
            var cap0 = new CaptureBufferSource(pass0, whiteUv, this::sampleTexture);
            renderer.render(be, 0.0f, new PoseStack(), cap0, LightTexture.pack(15, 15), OverlayTexture.NO_OVERLAY);
            cap0.flushAll();

            captureAnglePass(be, renderer, angleField, 180.0, pass1, whiteUv);
            int axis180 = detectRotationAxis(pass0, pass1);
            if (axis180 < 0 || !midpointsConverge(pass0, pass1, axis180)) {
                pass1.vertexCount = 0;
                captureAnglePass(be, renderer, angleField, Math.PI, pass1, whiteUv);
            }
        } catch (Throwable ignored) {
            return null;
        }
        int vc = (Math.min(pass0.vertexCount, pass1.vertexCount) / 4) * 4;
        if (vc == 0 || pass0.vertexCount != pass1.vertexCount) return null;

        // 仅统计移动的扇叶四边形，绝不把静止塔身混入轴心与包围盒。
        int movingQuads = 0;
        double sumDx = 0, sumDy = 0, sumDz = 0;
        double sumCx = 0, sumCy = 0, sumCz = 0;
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        boolean[] isMovingQuad = new boolean[vc / 4];

        for (int q = 0; q < isMovingQuad.length; q++) {
            boolean moved = false;
            int base = q * 4;
            for (int v = 0; v < 4; v++) {
                int p = (base + v) * 3;
                if (Math.abs(pass1.xyz[p] - pass0.xyz[p]) > 1.0e-3
                        || Math.abs(pass1.xyz[p + 1] - pass0.xyz[p + 1]) > 1.0e-3
                        || Math.abs(pass1.xyz[p + 2] - pass0.xyz[p + 2]) > 1.0e-3) {
                    moved = true;
                    break;
                }
            }
            if (!moved) continue;
            isMovingQuad[q] = true;
            movingQuads++;
            for (int v = 0; v < 4; v++) {
                int p = (base + v) * 3;
                float x0 = pass0.xyz[p], y0 = pass0.xyz[p + 1], z0 = pass0.xyz[p + 2];
                float x1 = pass1.xyz[p], y1 = pass1.xyz[p + 1], z1 = pass1.xyz[p + 2];
                sumDx += Math.abs(x1 - x0);
                sumDy += Math.abs(y1 - y0);
                sumDz += Math.abs(z1 - z0);
                sumCx += (x0 + x1) * 0.5;
                sumCy += (y0 + y1) * 0.5;
                sumCz += (z0 + z1) * 0.5;
                minX = Math.min(minX, Math.min(x0, x1));
                minY = Math.min(minY, Math.min(y0, y1));
                minZ = Math.min(minZ, Math.min(z0, z1));
                maxX = Math.max(maxX, Math.max(x0, x1));
                maxY = Math.max(maxY, Math.max(y0, y1));
                maxZ = Math.max(maxZ, Math.max(z0, z1));
            }
        }
        if (movingQuads == 0) return null;

        // 位移总和最小的轴即为旋转轴；在垂直旋转轴的 2D 平面内检查中点是否收敛。
        float ax = 0, ay = 0, az = 0;
        int axisIdx;
        if (sumDx <= sumDy && sumDx <= sumDz) { ax = 1.0f; axisIdx = 0; }
        else if (sumDy <= sumDx && sumDy <= sumDz) { ay = 1.0f; axisIdx = 1; }
        else { az = 1.0f; axisIdx = 2; }

        double mVerts = movingQuads * 4.0;
        boolean converged = midpointsConverge(pass0, pass1, axisIdx);
        float px = converged ? (float) (sumCx / mVerts) : (float) ((minX + maxX) * 0.5);
        float py = converged ? (float) (sumCy / mVerts) : (float) ((minY + maxY) * 0.5);
        float pz = converged ? (float) (sumCz / mVerts) : (float) ((minZ + maxZ) * 0.5);
        if (axisIdx == 0) px = (float) ((minX + maxX) * 0.5);
        else if (axisIdx == 1) py = (float) ((minY + maxY) * 0.5);
        else pz = (float) ((minZ + maxZ) * 0.5);

        DistantMeshBuilder rotorBuilder = new DistantMeshBuilder(true);
        try {
            for (int q = 0; q < isMovingQuad.length; q++) {
                int base = q * 4;
                if (isMovingQuad[q]) {
                    for (int v = 0; v < 4; v++) {
                        int i = base + v, p = i * 3, u = i * 2;
                        rotorBuilder.rawVertex(pass0.xyz[p] - px, pass0.xyz[p + 1] - py, pass0.xyz[p + 2] - pz,
                                pass0.uv[u], pass0.uv[u + 1], 15, 0, pass0.shade[i], pass0.face[i], pass0.rgb[i]);
                    }
                } else {
                    for (int v = 0; v < 4; v++) {
                        int i = base + v, p = i * 3, u = i * 2;
                        outStatic.add(pass0.xyz[p], pass0.xyz[p + 1], pass0.xyz[p + 2],
                                pass0.uv[u], pass0.uv[u + 1], pass0.shade[i], pass0.face[i], pass0.rgb[i]);
                    }
                }
            }
            DistantMesh rotorMesh = rotorBuilder.build();
            if (rotorMesh == null) return null;
            // 旋转扫掠范围只算一次，轴向沿用叶片厚度。
            float x = Math.max(Math.abs(rotorMesh.minX), Math.abs(rotorMesh.maxX));
            float y = Math.max(Math.abs(rotorMesh.minY), Math.abs(rotorMesh.maxY));
            float z = Math.max(Math.abs(rotorMesh.minZ), Math.abs(rotorMesh.maxZ));
            float radius = (float) Math.sqrt(x * x + y * y + z * z);
            return new RotorTemplate(rotorMesh, px, py, pz, ax, ay, az,
                    ax == 0 ? radius : x, ay == 0 ? radius : y, az == 0 ? radius : z);
        } catch (Throwable t) {
            rotorBuilder.discard();
            return null;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void captureAnglePass(BlockEntity be, BlockEntityRenderer renderer, Field angleField, double angle,
                                  TemplateAccumulator acc, float[] whiteUv) throws IllegalAccessException {
        setAngleField(angleField, be, angle);
        var cap = new CaptureBufferSource(acc, whiteUv, this::sampleTexture);
        renderer.render(be, 0.0f, new PoseStack(), cap, LightTexture.pack(15, 15), OverlayTexture.NO_OVERLAY);
        cap.flushAll();
    }

    private static int detectRotationAxis(TemplateAccumulator pass0, TemplateAccumulator pass1) {
        int vc = (Math.min(pass0.vertexCount, pass1.vertexCount) / 4) * 4;
        if (vc == 0 || pass0.vertexCount != pass1.vertexCount) return -1;
        double sumDx = 0, sumDy = 0, sumDz = 0;
        boolean anyMoved = false;
        for (int i = 0; i < vc; i++) {
            int p = i * 3;
            double dx = Math.abs(pass1.xyz[p] - pass0.xyz[p]);
            double dy = Math.abs(pass1.xyz[p + 1] - pass0.xyz[p + 1]);
            double dz = Math.abs(pass1.xyz[p + 2] - pass0.xyz[p + 2]);
            if (dx <= 1.0e-3 && dy <= 1.0e-3 && dz <= 1.0e-3) continue;
            anyMoved = true;
            sumDx += dx; sumDy += dy; sumDz += dz;
        }
        if (!anyMoved) return -1;
        if (sumDx <= sumDy && sumDx <= sumDz) return 0;
        return sumDy <= sumDx && sumDy <= sumDz ? 1 : 2;
    }

    private static boolean midpointsConverge(TemplateAccumulator pass0, TemplateAccumulator pass1, int axis) {
        int vc = (Math.min(pass0.vertexCount, pass1.vertexCount) / 4) * 4;
        double sumCx = 0, sumCy = 0, sumCz = 0;
        int movedCount = 0;
        for (int i = 0; i < vc; i++) {
            int p = i * 3;
            float x0 = pass0.xyz[p], y0 = pass0.xyz[p + 1], z0 = pass0.xyz[p + 2];
            float x1 = pass1.xyz[p], y1 = pass1.xyz[p + 1], z1 = pass1.xyz[p + 2];
            if (Math.abs(x1 - x0) <= 1.0e-3 && Math.abs(y1 - y0) <= 1.0e-3 && Math.abs(z1 - z0) <= 1.0e-3) continue;
            sumCx += (x0 + x1) * 0.5;
            sumCy += (y0 + y1) * 0.5;
            sumCz += (z0 + z1) * 0.5;
            movedCount++;
        }
        if (movedCount == 0) return false;
        double mx = sumCx / movedCount, my = sumCy / movedCount, mz = sumCz / movedCount;
        double maxPlaneDevSq = 0;
        for (int i = 0; i < vc; i++) {
            int p = i * 3;
            float x0 = pass0.xyz[p], y0 = pass0.xyz[p + 1], z0 = pass0.xyz[p + 2];
            float x1 = pass1.xyz[p], y1 = pass1.xyz[p + 1], z1 = pass1.xyz[p + 2];
            if (Math.abs(x1 - x0) <= 1.0e-3 && Math.abs(y1 - y0) <= 1.0e-3 && Math.abs(z1 - z0) <= 1.0e-3) continue;
            double dx = (x0 + x1) * 0.5 - mx, dy = (y0 + y1) * 0.5 - my, dz = (z0 + z1) * 0.5 - mz;
            // 仅计算垂直于旋转轴的 2D 旋转平面内的偏移，忽略轮毂沿旋转轴本身的厚度。
            double planeDevSq = switch (axis) {
                case 0 -> dy * dy + dz * dz;
                case 1 -> dx * dx + dz * dz;
                default -> dx * dx + dy * dy;
            };
            maxPlaneDevSq = Math.max(maxPlaneDevSq, planeDevSq);
        }
        return maxPlaneDevSq < 0.01;
    }

    private static void setAngleField(Field f, Object target, double angle) throws IllegalAccessException {
        if (f.getType() == float.class) f.setFloat(target, (float) angle);
        else f.setDouble(target, angle);
    }

    private static final ClassValue<Optional<Field>> ANGLE_FIELD_CACHE = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (String name : new String[]{"angle", "currentAngle", "bladeAngle", "rotorAngle"}) {
                    try {
                        Field f = c.getDeclaredField(name);
                        if (f.getType() == double.class || f.getType() == float.class) {
                            f.setAccessible(true);
                            return Optional.of(f);
                        }
                    } catch (NoSuchFieldException ignored) {}
                }
            }
            return Optional.empty();
        }
    };

    private RotorInstance[] collectRotors(MekanismCompat.SectionSnapshot snap, ModelTemplate[] templates) {
        int count = 0;
        for (MekanismCompat.MachineEntry e : snap.entries()) {
            int sIdx = e.stateIdx();
            if (sIdx >= 0 && sIdx < templates.length && templates[sIdx] != null && templates[sIdx].rotor != null) count++;
        }
        if (count == 0) return null;
        int minBuild = this.level != null ? this.level.getMinBuildHeight() : -64;
        int worldHeight = this.level != null ? Math.max(1, this.level.getMaxBuildHeight() - minBuild) : 384;
        var out = new RotorInstance[count];
        int k = 0;
        for (MekanismCompat.MachineEntry e : snap.entries()) {
            int sIdx = e.stateIdx();
            if (sIdx < 0 || sIdx >= templates.length || templates[sIdx] == null || templates[sIdx].rotor == null) continue;
            RotorTemplate rt = templates[sIdx].rotor;
            int idx = e.localIndex();
            int lx = idx & 15, lz = (idx >>> 4) & 15, ly = (idx >>> 8) & 15;
            int yHub = (int) Math.floor(snap.sy() * 16.0 + ly + rt.py);
            float degPerTick = Math.max(0.0f, 32.0f * (yHub - minBuild) / worldHeight);
            float radPerSec = degPerTick * DEG_PER_TICK_TO_RAD_PER_SEC;
            float phase = ((idx * 2654435761L) & 0xFFFF) * (6.2831853f / 65536.0f);
            out[k++] = new RotorInstance(rt, lx + rt.px, ly + rt.py, lz + rt.pz, phase, radPerSec);
        }
        return out;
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
                    int[] argb = new int[w * h];
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int abgr = img.getPixelRGBA(x, y);
                            argb[y * w + x] = ((abgr >>> 24) << 24)
                                    | ((abgr & 0xFF) << 16) | (((abgr >>> 8) & 0xFF) << 8) | ((abgr >>> 16) & 0xFF);
                        }
                    }
                    loaded = new SampledTexture(w, h, argb);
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
                int sky = (e.light() >>> 4) & 15, block = (tpl.rotor != null && sky > 0) ? 0 : (e.light() & 15);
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
            for (CaptureConsumer c : this.consumers.values()) if (c != null) c.flushQuad();
        }
    }

    private static final class CaptureConsumer implements VertexConsumer {
        private final TemplateAccumulator acc;
        private final float[] whiteUv;
        private final boolean atlas;
        private final SampledTexture sampled;
        private final Vector3f normalScratch = new Vector3f();
        private final float[] qx = new float[4], qy = new float[4], qz = new float[4], qu = new float[4], qv = new float[4];
        private final float[] qnx = new float[4], qny = new float[4], qnz = new float[4];
        private final int[] qrgb = new int[4];
        private int count;
        private float x, y, z, u, v, nx, ny = 1, nz;
        private int rgb = 0xFFFFFF;
        private boolean hasCurrent;

        CaptureConsumer(TemplateAccumulator acc, float[] whiteUv, boolean atlas, SampledTexture sampled) {
            this.acc = acc; this.whiteUv = whiteUv; this.atlas = atlas; this.sampled = sampled;
        }

        private void pushCurrent() {
            if (!this.hasCurrent) return;
            int idx = this.count;
            this.qx[idx] = this.x; this.qy[idx] = this.y; this.qz[idx] = this.z;
            this.qu[idx] = this.u; this.qv[idx] = this.v;
            this.qnx[idx] = this.nx; this.qny[idx] = this.ny; this.qnz[idx] = this.nz;
            this.qrgb[idx] = this.rgb;
            this.count = idx + 1;
            this.hasCurrent = false;
            if (this.count == 4) {
                flushQuad();
            }
        }

        void flushQuad() {
            pushCurrent();
            if (this.count < 4) {
                this.count = 0;
                return;
            }
            this.count = 0;
            // 优先使用模型变换后的法线；若缺失或退化，则对顺时针(CW)绕序的边向量叉乘取反得到外法向。
            float fnx = this.qnx[0] + this.qnx[1] + this.qnx[2] + this.qnx[3];
            float fny = this.qny[0] + this.qny[1] + this.qny[2] + this.qny[3];
            float fnz = this.qnz[0] + this.qnz[1] + this.qnz[2] + this.qnz[3];
            if (fnx * fnx + fny * fny + fnz * fnz < 1.0e-6f) {
                float ax = this.qx[1] - this.qx[0], ay = this.qy[1] - this.qy[0], az = this.qz[1] - this.qz[0];
                float bx = this.qx[2] - this.qx[0], by = this.qy[2] - this.qy[0], bz = this.qz[2] - this.qz[0];
                fnx = -(ay * bz - az * by);
                fny = -(az * bx - ax * bz);
                fnz = -(ax * by - ay * bx);
            }
            int dirIdx;
            if (fnx * fnx + fny * fny + fnz * fnz < 1.0e-10f) dirIdx = 1;
            else if (Math.abs(fny) >= Math.abs(fnx) && Math.abs(fny) >= Math.abs(fnz)) dirIdx = fny >= 0 ? 1 : 0;
            else if (Math.abs(fnz) >= Math.abs(fnx)) dirIdx = fnz >= 0 ? 3 : 2;
            else dirIdx = fnx >= 0 ? 5 : 4;
            float shade = SHADE_BY_DIR[dirIdx];

            int sampledColor = 0xFFFFFF;
            if (!this.atlas && this.sampled != null) {
                sampledColor = this.sampled.sampleQuad(
                        this.qu[0], this.qv[0], this.qu[1], this.qv[1],
                        this.qu[2], this.qv[2], this.qu[3], this.qv[3]);
            }

            for (int i = 0; i < 4; i++) {
                float fu = this.atlas ? this.qu[i] : this.whiteUv[0];
                float fv = this.atlas ? this.qv[i] : this.whiteUv[1];
                int color = (!this.atlas && this.sampled != null) ? multiplyRgb(this.qrgb[i], sampledColor) : this.qrgb[i];
                this.acc.add(this.qx[i], this.qy[i], this.qz[i], fu, fv, shade, (byte) dirIdx, color);
            }
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            pushCurrent();
            this.x = x; this.y = y; this.z = z;
            this.u = 0; this.v = 0; this.nx = 0; this.ny = 0; this.nz = 0; this.rgb = 0xFFFFFF;
            this.hasCurrent = true;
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

    private record SampledTexture(int width, int height, int[] argb) {
        int sampleQuad(float u0, float v0, float u1, float v1, float u2, float v2, float u3, float v3) {
            float cu = (u0 + u1 + u2 + u3) * 0.25f;
            float cv = (v0 + v1 + v2 + v3) * 0.25f;
            int c = samplePixel(cu, cv);
            if ((c >>> 24) >= 128) return c & 0xFFFFFF;
            // 中心为透明镂空时，取向中心收缩 50% 的 4 个内插点，避免边缘黑/透明像素污染整面。
            long sr = 0, sg = 0, sb = 0;
            int hits = 0;
            float[] us = {u0, u1, u2, u3};
            float[] vs = {v0, v1, v2, v3};
            for (int i = 0; i < 4; i++) {
                int p = samplePixel((us[i] + cu) * 0.5f, (vs[i] + cv) * 0.5f);
                if ((p >>> 24) >= 128) {
                    sr += (p >>> 16) & 255;
                    sg += (p >>> 8) & 255;
                    sb += p & 255;
                    hits++;
                }
            }
            if (hits > 0) {
                return ((int) (sr / hits) << 16) | ((int) (sg / hits) << 8) | (int) (sb / hits);
            }
            return 0x909090;
        }

        private int samplePixel(float u, float v) {
            float fu = u - (float) Math.floor(u), fv = v - (float) Math.floor(v);
            int px = Math.clamp((int) (fu * this.width), 0, this.width - 1);
            int py = Math.clamp((int) (fv * this.height), 0, this.height - 1);
            return this.argb[py * this.width + px];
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

        ModelTemplate finish(RotorTemplate rotor) {
            int quads = this.vertexCount / 4;
            int vc = quads * 4;
            return vc == 0 && rotor == null ? ModelTemplate.EMPTY : new ModelTemplate(vc,
                    Arrays.copyOf(this.xyz, vc * 3), Arrays.copyOf(this.uv, vc * 2),
                    Arrays.copyOf(this.shade, vc), Arrays.copyOf(this.face, vc), Arrays.copyOf(this.rgb, vc), rotor, Bounds.of(this.xyz, vc));
        }
    }

    private record RotorTemplate(DistantMesh mesh, float px, float py, float pz, float ax, float ay, float az,
                                 float hx, float hy, float hz) {}
    private record RotorInstance(RotorTemplate template, float wx, float wy, float wz, float phase, float radPerSec) {}

    private record Bounds(float cx, float cy, float cz, float hx, float hy, float hz) {
        static Bounds of(float[] xyz, int vertices) {
            if (vertices == 0) return null;
            float x0 = xyz[0], y0 = xyz[1], z0 = xyz[2], x1 = x0, y1 = y0, z1 = z0;
            for (int i = 3; i < vertices * 3; i += 3) {
                x0 = Math.min(x0, xyz[i]);
                y0 = Math.min(y0, xyz[i + 1]);
                z0 = Math.min(z0, xyz[i + 2]);
                x1 = Math.max(x1, xyz[i]);
                y1 = Math.max(y1, xyz[i + 1]);
                z1 = Math.max(z1, xyz[i + 2]);
            }
            return new Bounds((x0 + x1) * .5f, (y0 + y1) * .5f, (z0 + z1) * .5f,
                    (x1 - x0) * .5f, (y1 - y0) * .5f, (z1 - z0) * .5f);
        }
    }

    private record ModelTemplate(int vertexCount, float[] xyz, float[] uv, float[] shade, byte[] face, int[] rgb,
                                 RotorTemplate rotor, Bounds bounds) {
        static final ModelTemplate EMPTY = new ModelTemplate(0, new float[0], new float[0], new float[0],
                new byte[0], new int[0], null, null);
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
        this.bakeQueue.clear();
        discardCompletedBakes();
        for (Entry e : this.sections.values()) e.closeMesh();
        this.sections.clear(); this.spatialBuckets.clear();
        nativeCandidates.clear();
        this.candidates.clear(); this.residentMeshes.clear();
        this.candidatesDirty = true;
    }

    private record Update(SectionStorage storage, MekanismCompat.SectionSnapshot snapshot) {}
    // 取消的任务只归还在途名额，空快照不会触发失败重试。
    private record BakeResult(long key, int generation, MekanismCompat.SectionSnapshot snapshot, boolean failed,
                              DistantMeshBuilder.CpuMesh mesh, RotorInstance[] rotors) {}

    private static final class Entry {
        volatile int revision;
        MekanismCompat.SectionSnapshot snapshot;
        DistantMesh mesh;
        RotorInstance[] rotors;
        int failures;
        long retryTick;
        boolean baked;
        Entry(MekanismCompat.SectionSnapshot snapshot) { this.snapshot = snapshot; }
        void closeMesh() {
            if (this.mesh != null) { this.mesh.free(); this.mesh = null; }
            this.rotors = null;
            this.baked = false;
        }
    }
}
