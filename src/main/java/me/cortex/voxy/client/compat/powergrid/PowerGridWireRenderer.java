package me.cortex.voxy.client.compat.powergrid;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.compat.create.DistantLightSampler;
import me.cortex.voxy.client.compat.create.DistantMesh;
import me.cortex.voxy.client.compat.create.DistantMeshBuilder;
import me.cortex.voxy.client.compat.create.DistantShaders;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import me.cortex.voxy.client.compat.NearbyBuckets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class PowerGridWireRenderer implements LodPipelineHooks.Renderer {
    static final int SHAPE_CATENARY = 0;
    static final int SHAPE_POLYLINE = 1;
    static final int MAX_POLYLINE_POINTS = 4096;
    private static final java.util.Set<String> WIRE_TYPES = java.util.Set.of(
            "powergrid:hanging_wire", "powergrid:block_wire", "powergrid:cord", "powergrid:string_light_cord");
    private static final int MAX_SEGMENTS = 192;
    private static final long SAVE_INTERVAL_MS = 2000;
    private static volatile PowerGridWireRenderer active;
    private final ReferenceLinkedOpenHashSet<Entity> changed = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<Entity> moving = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<Entity> audit = new ReferenceLinkedOpenHashSet<>();
    private final Map<UUID, Entity> live = new HashMap<>();
    private final Map<UUID, Entry> wires = new HashMap<>();
    private final Map<Class<?>, Reflection> reflections = new HashMap<>();
    private ClientLevel loadedLevel;
    private boolean storageLoaded;
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ArrayList<Entry>> buckets = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private final ArrayList<Entry> spanning = new ArrayList<>();
    private final ArrayList<Entry> nearby = new ArrayList<>();
    private final ReferenceLinkedOpenHashSet<Entry> pending = new ReferenceLinkedOpenHashSet<>();
    private final ConcurrentLinkedQueue<Entry> warmed = new ConcurrentLinkedQueue<>();
    private Vec3 lastCamera = Vec3.ZERO;
    private double lastRange = -1;
    private int tick;

    public static volatile int wireCount;
    public static volatile int lastFrameDrawn;

    public record Source(double x1, double y1, double z1, double x2, double y2, double z2,
                         double length, float thickness, int color, int shape, double[] points) {
        Source(double x1, double y1, double z1, double x2, double y2, double z2,
               double length, float thickness, int color) {
            this(x1, y1, z1, x2, y2, z2, length, thickness, color, SHAPE_CATENARY, null);
        }

        boolean valid() {
            boolean base = Double.isFinite(x1) && Double.isFinite(y1) && Double.isFinite(z1)
                    && Double.isFinite(x2) && Double.isFinite(y2) && Double.isFinite(z2)
                    && Double.isFinite(length) && length > 0 && Float.isFinite(thickness) && thickness > 0;
            if (!base || (shape != SHAPE_CATENARY && shape != SHAPE_POLYLINE)) return false;
            if (shape == SHAPE_CATENARY) return true;
            if (points == null || points.length < 6 || points.length % 3 != 0
                    || points.length > MAX_POLYLINE_POINTS * 3) return false;
            for (double point : points) if (!Double.isFinite(point)) return false;
            return true;
        }

        long signature() {
            long h = Double.doubleToLongBits(x1);
            h = h * 31 + Double.doubleToLongBits(y1); h = h * 31 + Double.doubleToLongBits(z1);
            h = h * 31 + Double.doubleToLongBits(x2); h = h * 31 + Double.doubleToLongBits(y2);
            h = h * 31 + Double.doubleToLongBits(z2); h = h * 31 + Double.doubleToLongBits(length);
            h = h * 31 + Float.floatToIntBits(thickness); h = h * 31 + color; h = h * 31 + shape;
            h = h * 31 + java.util.Arrays.hashCode(points);
            return h;
        }
    }

    private final class Entry implements Runnable {
        final UUID id;
        final Source source;
        final double x0, y0, z0, x1, y1, z1;
        final long key;
        final boolean longSpan;
        boolean nearby;
        DistantMesh mesh;
        float[] bounds;
        final long signature;
        long lastSavedMs;
        boolean savePending;

        long lightRebuildAfterNanos;

        Entry(UUID id, Source source, long signature) {
            this.id = id;
            this.source = source;
            this.signature = signature;
            double ax = Math.min(source.x1, source.x2), bx = Math.max(source.x1, source.x2);
            double ay = Math.min(source.y1, source.y2), by = Math.max(source.y1, source.y2);
            double az = Math.min(source.z1, source.z2), bz = Math.max(source.z1, source.z2);
            if (source.shape == SHAPE_POLYLINE) {
                var pts = source.points;
                for (int i = 0; i < pts.length; i += 3) {
                    ax = Math.min(ax, pts[i]); bx = Math.max(bx, pts[i]);
                    ay = Math.min(ay, pts[i + 1]); by = Math.max(by, pts[i + 1]);
                    az = Math.min(az, pts[i + 2]); bz = Math.max(bz, pts[i + 2]);
                }
            } else {
                // 悬链线下垂量不会超过弧长，渲染时再按实际网格收紧。
                ay -= source.length;
            }
            double pad = Math.max(.023, source.thickness);
            x0 = ax - pad; y0 = ay - pad; z0 = az - pad;
            x1 = bx + pad; y1 = by + pad; z1 = bz + pad;
            longSpan = x1 - x0 > 256 || z1 - z0 > 256;
            key = ((long) Math.floor((x0 + x1) / 256) << 32) ^ ((long) Math.floor((z0 + z1) / 256) & 0xffffffffL);
        }

        double distanceSq(double x, double y, double z) {
            double dx = Math.max(0, Math.max(x0 - x, x - x1));
            double dy = Math.max(0, Math.max(y0 - y, y - y1));
            double dz = Math.max(0, Math.max(z0 - z, z - z1));
            return dx * dx + dy * dy + dz * dz;
        }

        void close() {
            if (mesh != null) mesh.free();
            mesh = null;
            bounds = null;
        }

        @Override
        public void run() {
            warmed.offer(this);
        }
    }

    private void index(Entry entry) {
        wires.put(entry.id, entry);
        if (entry.longSpan) spanning.add(entry);
        else buckets.computeIfAbsent(entry.key, k -> new ArrayList<>()).add(entry);
        if (lastRange >= 0) consider(entry, lastCamera, lastRange + 64);
    }

    private void forget(Entry entry) {
        var list = entry.longSpan ? spanning : buckets.get(entry.key);
        list.remove(entry);
        if (!entry.longSpan && list.isEmpty()) buckets.remove(entry.key);
        if (entry.nearby) nearby.remove(entry);
        entry.nearby = false;
        pending.remove(entry);
        entry.close();
    }

    private void consider(Entry entry, Vec3 cam, double range) {
        if (entry.nearby || entry.distanceSq(cam.x, cam.y, cam.z) > range * range) return;
        nearby.add(entry);
        entry.nearby = true;
        pending.add(entry);
    }

    private void refresh(Vec3 cam, double range) {
        if (range == lastRange && cam.distanceToSqr(lastCamera) < 32 * 32) return;
        lastCamera = cam;
        lastRange = range;
        double unload = range + 128;
        nearby.removeIf(entry -> {
            if (entry.distanceSq(cam.x, cam.y, cam.z) <= unload * unload) return false;
            entry.nearby = false;
            pending.remove(entry);
            entry.close();
            return true;
        });
        int radius = (int) Math.ceil((range + 64 + 128) / 128);
        NearbyBuckets.forEach(buckets, (int) Math.floor(cam.x / 128), (int) Math.floor(cam.z / 128),
                radius, list -> {
                    for (Entry entry : list) consider(entry, cam, range + 64);
                });
        for (Entry entry : spanning) consider(entry, cam, range + 64);
    }

    public static void onWireChanged(Entity entity) {
        var renderer = active;
        if (renderer == null || entity.level() != renderer.loadedLevel) return;
        var mc = Minecraft.getInstance();
        if (mc.isSameThread()) renderer.changed.add(entity);
        else mc.execute(() -> onWireChanged(entity));
    }

    private void track(Entity entity) {
        Entity old = live.put(entity.getUUID(), entity);
        if (old != null && old != entity) untrack(old);
        changed.add(entity);
    }

    private void untrack(Entity entity) {
        live.remove(entity.getUUID(), entity);
        changed.remove(entity);
        moving.remove(entity);
        audit.remove(entity);
    }

    @SubscribeEvent(priority = net.neoforged.bus.api.EventPriority.LOWEST)
    public void onEntityJoin(EntityJoinLevelEvent event) {
        if (event.getLevel() == loadedLevel && isWire(event.getEntity())) {
            track(event.getEntity());
        }
    }

    @SubscribeEvent
    public void onEntityLeave(EntityLeaveLevelEvent event) {
        Entity entity = event.getEntity();
        if (!(event.getLevel() instanceof ClientLevel level) || !isWire(entity)) return;
        if (level != loadedLevel) return;
        untrack(entity);
        var reason = entity.getRemovalReason();
        var player = Minecraft.getInstance().player;
        boolean removedNearby = player != null && entity.distanceToSqr(player) < 32.0 * 32.0;
        if (reason == Entity.RemovalReason.KILLED || (reason == Entity.RemovalReason.DISCARDED && removedNearby)) {
            Entry removed = wires.remove(entity.getUUID());
            if (removed != null) forget(removed);
            PowerGridWireStore.remove(storageFor(level), entity.getUUID());
        } else {
            capture(level, entity, true);
        }
        wireCount = wires.size();
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var cfg = VoxyConfig.CONFIG;
        if (mc.level == null || !cfg.distantPowerGridWires || !cfg.isRenderingEnabled()) {
            if (!nearby.isEmpty()) releaseNearby();
            if (loadedLevel != null && mc.level != loadedLevel) clear();
            return;
        }
        ensureDimension(mc.level);
        refresh(mc.gameRenderer.getMainCamera().getPosition(), cfg.createRenderDistance(cfg.distantPowerGridWireMaxChunks));
        if ((++tick & 1) != 0) return;
        // 静态线路约两秒轮查一遍；动态端点及同步包仍按原频率处理。
        int auditCount = Math.min(128, (audit.size() + 19) / 20);
        for (int i = 0; i < auditCount; i++) changed.add(audit.removeFirst());
        if (!moving.isEmpty()) changed.addAll(moving);
        while (!changed.isEmpty()) {
            Entity entity = changed.removeFirst();
            if (live.get(entity.getUUID()) != entity) continue;
            if (entity.isRemoved()) {
                untrack(entity);
                continue;
            }
            capture(mc.level, entity, false);
        }
        for (Entry entry; (entry = warmed.poll()) != null;) {
            if (entry.nearby) pending.add(entry);
        }
        long now = System.nanoTime();
        int budget = 16;
        for (int checks = Math.min(64, pending.size()); checks > 0 && budget > 0; checks--) {
            Entry entry = pending.removeFirst();
            if (now < entry.lightRebuildAfterNanos) {
                pending.add(entry);
                continue;
            }
            budget--;
            var previousBounds = entry.bounds;
            var next = bake(mc.level, entry.source, entry);
            if (next != null) {
                if (entry.mesh != null) entry.mesh.free();
                entry.mesh = next;
            } else {
                entry.bounds = previousBounds;
                pending.add(entry);
            }
            entry.lightRebuildAfterNanos = now + (next == null ? 5_000_000_000L : 500_000_000L);
        }
        wireCount = wires.size();
    }

    @SubscribeEvent
    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        var level = Minecraft.getInstance().level;
        if (level != null && level == loadedLevel) checkpoint(level);
        clear();
    }

    private void ensureDimension(ClientLevel level) {
        if (level != loadedLevel) {
            if (loadedLevel != null) checkpoint(loadedLevel);
            clear();
            loadedLevel = level;
            active = this;
            for (Entity entity : level.entitiesForRendering()) {
                if (isWire(entity)) track(entity);
            }
        }
        if (storageLoaded) return;
        var storage = storageFor(level);
        if (storage == null) return;
        for (var stored : PowerGridWireStore.loadAll(storage)) {
            if (!wires.containsKey(stored.id())) index(new Entry(stored.id(), stored.source(), stored.source().signature()));
        }
        storageLoaded = true;
    }

    private void capture(ClientLevel level, Entity entity, boolean forceSave) {
        Class<?> type = entity.getClass();
        Reflection reflection = reflections.get(type);
        if (reflection == null) {
            if (reflections.containsKey(type)) {
                moving.remove(entity);
                audit.remove(entity);
                return;
            }
            try {
                reflection = new Reflection(type, wireType(entity));
                reflections.put(type, reflection);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                reflections.put(type, null);
                Logger.error("Unsupported PowerGrid wire type " + type.getName(), error);
                return;
            }
        }
        try {
            if (!forceSave) {
                if (reflection.moving(entity)) {
                    audit.remove(entity);
                    moving.add(entity);
                } else {
                    moving.remove(entity);
                    audit.add(entity);
                }
            }
            UUID id = entity.getUUID();
            Entry entry = wires.get(id);
            Source source = reflection.read(entity, entry);
            if (source == null) return;
            boolean unchanged = entry != null && source == entry.source;
            if (!unchanged && !source.valid()) return;
            long signature = unchanged ? entry.signature : source.signature();
            if (entry == null || entry.signature != signature) {
                long lastSave = entry == null ? 0 : entry.lastSavedMs;
                if (entry != null) forget(entry);
                entry = new Entry(id, source, signature);
                entry.lastSavedMs = lastSave;
                entry.savePending = true;
                index(entry);
            }
            if (!entry.savePending) return;
            long now = System.currentTimeMillis();
            if (forceSave || now - entry.lastSavedMs >= SAVE_INTERVAL_MS) {
                entry.savePending = !PowerGridWireStore.save(storageFor(level), id, source);
                entry.lastSavedMs = now;
            }
        } catch (ReflectiveOperationException | ClassCastException error) {
            reflections.put(type, null);
            moving.remove(entity);
            audit.remove(entity);
            Logger.error("Reading PowerGrid wire " + type.getName(), error);
        }
    }

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        var level = Minecraft.getInstance().level;
        if (!VoxyConfig.CONFIG.distantPowerGridWires || level == null || level != loadedLevel) return;
        for (var id : live.keySet()) {
            var entry = wires.get(id);
            if (entry == null || entry.mesh == null) continue;
            var s = entry.source;
            batch.segments((s.x1 + s.x2) * .5, s.y1, (s.z1 + s.z2) * .5, entry.mesh, entry.bounds);
        }
    }

    @Override
    public void render(me.cortex.voxy.client.core.AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        lastFrameDrawn = 0;
        var cfg = VoxyConfig.CONFIG;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != loadedLevel || !cfg.isRenderingEnabled() || !cfg.distantPowerGridWires || wires.isEmpty()) return;
        double max = cfg.createRenderDistance(cfg.distantPowerGridWireMaxChunks);
        double maxSq = max * max;
        pipeline.setupAndBindOpaque(viewport);
        boolean active = false;
        boolean curved = false;
        int drawn = 0;
        try {
            for (int i = 0; i < nearby.size(); i++) {
                Entry entry = nearby.get(i);
                if (entry.mesh == null || live.containsKey(entry.id)) continue;
                if (entry.distanceSq(viewport.cameraX, viewport.cameraY, viewport.cameraZ) > maxSq) continue;
                Source s = entry.source;
                double ox = (s.x1 + s.x2) * 0.5, oy = s.y1, oz = (s.z1 + s.z2) * 0.5;
                var mesh = entry.mesh;
                if (!mesh.prepareAt(viewport, ox, oy, oz)) continue;
                if (!active) {
                    DistantShaders.forPipeline(pipeline, false).bind();
                    DistantShaders.bindTextures();
                    curved = DistantShaders.uploadWorldCurvature(viewport.MVP, viewport);
                    glEnable(GL_DEPTH_TEST); glDepthFunc(depthFunc); glDepthMask(true);
                    glDisable(GL_CULL_FACE);
                    glEnable(GL_STENCIL_TEST); glStencilFunc(GL_ALWAYS, 3, 0xFF);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    active = true;
                }
                pipeline.staticMeshes.submit(pipeline, viewport, mesh, curved);
                drawn++;
            }
            pipeline.staticMeshes.flush(pipeline, viewport);
        } finally {
            if (active) {
                glBindVertexArray(0); glUseProgram(0);
                glStencilFunc(GL_EQUAL, 1, 0x1); glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            }
            lastFrameDrawn = drawn;
        }
    }

    private static DistantMesh bake(ClientLevel level, Source s, Entry wire) {
        var builder = new DistantMeshBuilder(false);
        try {
            var sprite = Minecraft.getInstance().getBlockRenderer().getBlockModel(Blocks.WHITE_CONCRETE.defaultBlockState())
                    .getParticleIcon(net.neoforged.neoforge.client.model.data.ModelData.EMPTY);
            float u = (sprite.getU0() + sprite.getU1()) * 0.5f;
            float v = (sprite.getV0() + sprite.getV1()) * 0.5f;
            double ox = (s.x1 + s.x2) * 0.5, oy = s.y1, oz = (s.z1 + s.z2) * 0.5;
            if (s.shape == SHAPE_POLYLINE) {
                double[] points = s.points;
                wire.bounds = new float[(points.length / 3 - 1) * 6];
                for (int i = 3; i < points.length; i += 3) {
                    Vec3 previous = new Vec3(points[i - 3] - ox, points[i - 2] - oy, points[i - 1] - oz);
                    Vec3 next = new Vec3(points[i] - ox, points[i + 1] - oy, points[i + 2] - oz);
                    if (previous.distanceToSqr(next) < 1.0e-10) continue;
                    Vec3 worldMid = previous.add(next).scale(0.5).add(ox, oy, oz);
                    int light = DistantLightSampler.samplePeek(level, (int) Math.floor(worldMid.x),
                            (int) Math.floor(worldMid.y), (int) Math.floor(worldMid.z), wire);
                    builder.beginSegment();
                    emitPrism(builder, previous, next, Math.max(0.0225f, s.thickness), u, v,
                            DistantLightSampler.sky(light), DistantLightSampler.block(light), s.color);
                    builder.endSegment(wire.bounds, i / 3 - 1);
                }
                return builder.buildPolyline();
            }
            double hx = s.x2 - s.x1, hz = s.z2 - s.z1, horizontal = Math.sqrt(hx * hx + hz * hz);
            double vertical = s.y2 - s.y1;
            int segments = Math.clamp((int) Math.ceil(s.length / 2.0), 5, MAX_SEGMENTS);
            Catenary curve = new Catenary(horizontal, vertical, Math.max(s.length, Math.sqrt(horizontal * horizontal + vertical * vertical) + 0.001));
            wire.bounds = new float[segments * 6];
            Vec3 previous = point(curve, 0, segments, hx, hz, horizontal);
            for (int i = 1; i <= segments; i++) {
                Vec3 next = point(curve, i, segments, hx, hz, horizontal);
                Vec3 worldMid = previous.add(next).scale(0.5).add(ox, oy, oz);
                int light = DistantLightSampler.samplePeek(level, (int) Math.floor(worldMid.x),
                        (int) Math.floor(worldMid.y), (int) Math.floor(worldMid.z), wire);
                builder.beginSegment();
                emitPrism(builder, previous, next, Math.max(0.0225f, s.thickness), u, v,
                        DistantLightSampler.sky(light), DistantLightSampler.block(light), s.color);
                builder.endSegment(wire.bounds, i - 1);
                previous = next;
            }
            return builder.buildPolyline();
        } catch (Throwable t) {
            builder.discard();
            Logger.error("Baking PowerGrid wire LOD", t);
            return null;
        }
    }

    private static Vec3 point(Catenary c, int i, int count, double hx, double hz, double horizontal) {
        double x = ((double) i / count - 0.5) * horizontal;
        if (horizontal < 1.0e-6) return new Vec3(0, c.dy * i / count, 0);
        return new Vec3(hx / horizontal * x, c.y(x), hz / horizontal * x);
    }

    private static void emitPrism(DistantMeshBuilder b, Vec3 a, Vec3 z, float thickness,
                                  float u, float v, int sky, int block, int color) {
        Vec3 d = z.subtract(a).normalize();
        Vec3 side = d.cross(new Vec3(0, 1, 0));
        if (side.lengthSqr() < 1.0e-8) side = d.cross(new Vec3(1, 0, 0));
        side = side.normalize().scale(thickness * 0.5);
        Vec3 up = d.cross(side).normalize().scale(thickness * 0.5);
        Vec3[] p = {a.add(side).add(up), a.subtract(side).add(up), a.subtract(side).subtract(up), a.add(side).subtract(up)};
        Vec3[] q = {z.add(side).add(up), z.subtract(side).add(up), z.subtract(side).subtract(up), z.add(side).subtract(up)};
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            Vec3 normal = p[i].subtract(a).add(p[j].subtract(a)).normalize();
            Direction face = face(normal);
            float shade = switch (face) { case DOWN -> 0.5f; case NORTH, SOUTH -> 0.8f; case WEST, EAST -> 0.6f; default -> 1.0f; };
            raw(b, p[i], u, v, sky, block, shade, face, color);
            raw(b, p[j], u, v, sky, block, shade, face, color);
            raw(b, q[j], u, v, sky, block, shade, face, color);
            raw(b, q[i], u, v, sky, block, shade, face, color);
        }
    }

    private static void raw(DistantMeshBuilder b, Vec3 p, float u, float v, int sky, int block,
                            float shade, Direction face, int color) {
        b.rawVertex((float) p.x, (float) p.y, (float) p.z, u, v, sky, block, shade,
                face.get3DDataValue(), color & 0xFFFFFF);
    }

    private static Direction face(Vec3 n) {
        double ax = Math.abs(n.x), ay = Math.abs(n.y), az = Math.abs(n.z);
        if (ay >= ax && ay >= az) return n.y >= 0 ? Direction.UP : Direction.DOWN;
        if (az >= ax) return n.z >= 0 ? Direction.SOUTH : Direction.NORTH;
        return n.x >= 0 ? Direction.EAST : Direction.WEST;
    }

    private static boolean isWire(Entity entity) {
        return WIRE_TYPES.contains(wireType(entity));
    }

    private static String wireType(Entity entity) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    private static me.cortex.voxy.common.config.section.SectionStorage storageFor(ClientLevel level) {
        var engine = me.cortex.voxy.commonImpl.WorldIdentifier.ofEngineNullable(level);
        return engine == null ? null : engine.storage;
    }

    @Override
    public void onResourceReload() {
        releaseNearby();
    }

    private void releaseNearby() {
        for (Entry entry : nearby) {
            entry.nearby = false;
            entry.close();
        }
        nearby.clear();
        pending.clear();
        warmed.clear();
        lastRange = -1;
    }

    private void checkpoint(ClientLevel level) {
        var storage = storageFor(level);
        for (Entry entry : wires.values()) if (entry.savePending) PowerGridWireStore.save(storage, entry.id, entry.source);
    }

    private void clear() {
        releaseNearby();
        buckets.clear();
        spanning.clear();
        wires.clear();
        live.clear();
        changed.clear();
        moving.clear();
        audit.clear();
        if (active == this) active = null;
        loadedLevel = null;
        storageLoaded = false;
        reflections.clear();
        wireCount = 0; lastFrameDrawn = 0;
    }

    private static final class Reflection {
        final boolean polyline;
        final Field dynamic;
        final Field terminal1, terminal2, placedLength, segments, pointDirection, pointLength;
        final Method getWireEntry, getColor, thickness, texture;

        Reflection(Class<?> wireClass, String type) throws ReflectiveOperationException {
            polyline = "powergrid:block_wire".equals(type);
            Field flags = null;
            if (!polyline) {
                try {
                    flags = findField(wireClass, "dynamic");
                } catch (NoSuchFieldException ignored) {
                    // 旧版没有动态标记，沿用高频轮询。
                }
            }
            dynamic = flags;
            terminal1 = polyline ? null : wireClass.getField("terminalPos1");
            terminal2 = polyline ? null : wireClass.getField("terminalPos2");
            placedLength = polyline ? null : findField(wireClass, "placedLength");
            segments = polyline ? wireClass.getField("segments") : null;
            Class<?> point = polyline ? Class.forName("org.patryk3211.powergrid.electricity.wire.BlockWireEntity$Point") : null;
            pointDirection = polyline ? point.getField("direction") : null;
            pointLength = polyline ? point.getField("gridLength") : null;
            getWireEntry = wireClass.getMethod("getWireEntry");
            getColor = wireClass.getMethod("getColor");
            Class<?> entry = getWireEntry.getReturnType();
            thickness = entry.getMethod("wireThickness");
            texture = entry.getMethod("texture");
        }

        boolean moving(Entity entity) throws IllegalAccessException {
            return !polyline && (dynamic == null || dynamic.getType() != byte.class || dynamic.getByte(entity) != 0);
        }

        Source read(Entity entity, Entry cached) throws ReflectiveOperationException {
            Object entry = getWireEntry.invoke(entity);
            if (entry == null) return null;
            float width = ((Number) thickness.invoke(entry)).floatValue();
            int dye = ((Number) getColor.invoke(entity)).intValue();
            int color = dye == -1 ? materialColor(String.valueOf(texture.invoke(entry))) : dye;
            if (polyline) return readPolyline(entity, width, color, cached);
            Vec3 a = (Vec3) terminal1.get(entity), b = (Vec3) terminal2.get(entity);
            if (a == null || b == null) return null;
            double length = ((Number) placedLength.get(entity)).doubleValue();
            if (cached != null) {
                Source old = cached.source;
                if (old.shape == SHAPE_CATENARY && old.length == length && old.thickness == width && old.color == color
                        && old.x1 == a.x && old.y1 == a.y && old.z1 == a.z
                        && old.x2 == b.x && old.y2 == b.y && old.z2 == b.z) return old;
            }
            return new Source(a.x, a.y, a.z, b.x, b.y, b.z, length, width, color);
        }

        private Source readPolyline(Entity entity, float width, int color, Entry cached) throws ReflectiveOperationException {
            List<?> sourceSegments = (List<?>) segments.get(entity);
            if (sourceSegments == null || sourceSegments.isEmpty()
                    || sourceSegments.size() + 1 > MAX_POLYLINE_POINTS) return null;
            int size = (sourceSegments.size() + 1) * 3;
            double[] previous = cached == null ? null : cached.source.points;
            boolean same = previous != null && previous.length == size;
            double[] points = same ? previous : new double[size];
            double x = entity.getX(), y = entity.getY(), z = entity.getZ();
            if (same && (points[0] != x || points[1] != y || points[2] != z)) {
                same = false;
                points = new double[size];
            }
            if (!same) {
                points[0] = x;
                points[1] = y;
                points[2] = z;
            }
            double length = 0.0;
            int offset = 3;
            for (Object segment : sourceSegments) {
                Direction direction = (Direction) pointDirection.get(segment);
                double segmentLength = pointLength.getInt(segment) / 16.0;
                x += direction.getStepX() * segmentLength;
                y += direction.getStepY() * segmentLength;
                z += direction.getStepZ() * segmentLength;
                if (same && (points[offset] != x || points[offset + 1] != y || points[offset + 2] != z)) {
                    points = previous.clone();
                    same = false;
                }
                if (!same) {
                    points[offset] = x;
                    points[offset + 1] = y;
                    points[offset + 2] = z;
                }
                offset += 3;
                length += Math.abs(segmentLength);
            }
            if (same && cached.source.thickness == width && cached.source.color == color) return cached.source;
            return new Source(points[0], points[1], points[2], x, y, z,
                    length, width, color, SHAPE_POLYLINE, points);
        }

        private static Field findField(Class<?> type, String name) throws ReflectiveOperationException {
            for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
                try {
                    Field field = cursor.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                }
            }
            throw new NoSuchFieldException(name);
        }
    }

    private static int materialColor(String texture) {
        String s = texture.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("gold")) return 0xD6A82E;
        if (s.contains("iron")) return 0x8B8B86;
        if (s.contains("insulated") || s.contains("cord")) return 0x3D332B;
        return 0xB66A3C;
    }

    private static final class Catenary {
        final double a, b, c, dy;

        Catenary(double dx, double dy, double length) {
            this.dy = dy;
            if (dx < 1.0e-6) { a = b = c = 0; return; }
            double r = Math.sqrt(Math.max(0, length * length - dy * dy)) / dx;
            r = Math.max(1.000001, r);
            double x = r < 3 ? Math.sqrt(6 * (r - 1)) : Math.log(2 * r) + Math.log(Math.log(2 * r));
            for (int i = 0; i < 5; i++) x -= (Math.sinh(x) - r * x) / (Math.cosh(x) - r);
            a = dx / (2 * x);
            double z = Math.clamp(dy / length, -0.999999, 0.999999);
            b = -a * 0.5 * Math.log((1 + z) / (1 - z));
            c = 0.5 * (dy - length / Math.tanh(x));
        }

        double y(double x) { return a * Math.cosh((x - b) / a) + c; }
    }
}
