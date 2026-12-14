package me.cortex.voxy.client.compat.create;

import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import com.simibubi.create.AllPartialModels;
import com.simibubi.create.CreateClient;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackShape;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.NativeDepthProtection;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.compat.SectionHandoff;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL11C.GL_ALWAYS;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_EQUAL;
import static org.lwjgl.opengl.GL11C.GL_KEEP;
import static org.lwjgl.opengl.GL11C.GL_REPLACE;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.glDepthFunc;
import static org.lwjgl.opengl.GL11C.glDepthMask;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL11C.glStencilFunc;
import static org.lwjgl.opengl.GL11C.glStencilOp;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL20C.glUseProgram;

public final class DistantTrackRenderer implements LodPipelineHooks.Renderer {
    private static final long RECHECK_INTERVAL_MS = 5000;
    private static final long COMPILED_GRACE_MS = 400;

    private static final class MeshUnit {
        final DistantMesh mesh;
        final double ox, oy, oz;
        final BlockPos gate;
        final boolean bezier;
        final float[] bounds;
        //Last time isSectionCompiled was true, for the straight-track handover hysteresis
        long lastCompiledMs;
        // 重建期间，新旧轨道表可同时持有未变化的区段。
        int owners = 1;
        List<StraightBlock> blocks;
        int[] lights;

        MeshUnit(DistantMesh mesh, double ox, double oy, double oz, BlockPos gate, boolean bezier, float[] bounds) {
            this.bounds = bounds;
            this.mesh = mesh;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.gate = gate;
            this.bezier = bezier;
        }

        void close() {
            if (--owners == 0) this.mesh.free();
        }
    }

    private final NativeDepthProtection.Candidates<MeshUnit> nativeCandidates = new NativeDepthProtection.Candidates<>();
    private List<MeshUnit> units = new ArrayList<>();
    private Long2ObjectMap<MeshUnit> straightUnits = Long2ObjectMaps.emptyMap();
    private long lastCheckMs;
    private net.minecraft.client.multiplayer.ClientLevel bakedLevel;
    private net.minecraft.client.multiplayer.ClientLevel checkedLevel;
    private boolean rebakePending;
    private boolean rebuilding;
    private long resourceGeneration;
    private static final int MESH_ATTEMPTS_PER_TICK = 2;
    private BakeTask pendingBake;

    private final class BakeTask {
        final net.minecraft.client.multiplayer.ClientLevel level;
        final long generation;
        final Object railways = CreateClient.RAILWAYS;
        final long version = CreateClient.RAILWAYS.version;
        final List<TrackGraph> graphs = new ArrayList<>(CreateClient.RAILWAYS.trackNetworks.values());
        final GraphState[] states = new GraphState[this.graphs.size()];
        final List<MeshUnit> replacement = new ArrayList<>();
        java.util.Iterator<Map.Entry<Long, List<StraightBlock>>> sections;
        java.util.Iterator<Turn> turns;
        final Long2ObjectOpenHashMap<MeshUnit> straightUnits = new Long2ObjectOpenHashMap<>();
        Preparation preparation = new Preparation();

        BakeTask(net.minecraft.client.multiplayer.ClientLevel level, long generation) {
            this.level = level;
            this.generation = generation;
            for (int i = 0; i < this.graphs.size(); i++) {
                this.states[i] = graphStates.get(graphs.get(i).id);
            }
        }
    }

    //Diagnostics for /voxy debug trains
    public static volatile int tileCount;
    public static volatile int lastFrameTilesDrawn;

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantTracks || Minecraft.getInstance().level != bakedLevel) return;
        if (nativeCandidates.refresh(batch, 0)) {
            for (var unit : units) nativeCandidates.offer(unit, unit.gate.getX() >> 4, unit.gate.getZ() >> 4);
        }
        for (int i = 0; i < nativeCandidates.size(); i++) {
            var unit = nativeCandidates.get(i);
            if (!batch.section(unit.gate.getX() >> 4, unit.gate.getY() >> 4, unit.gate.getZ() >> 4, unit.bezier)) continue;
            batch.segments(unit.ox, unit.oy, unit.oz, unit.mesh, unit.bounds);
        }
    }

    @Override
    public void render(me.cortex.voxy.client.core.AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        pipeline.setupAndBindOpaque(viewport);
        //renderCommon only reads viewProjection (copies via transform.set), never mutates it
        this.renderCommon(pipeline, viewport, viewport.MVP,
                viewport.cameraX, viewport.cameraY, viewport.cameraZ, depthFunc);
    }

    private void renderCommon(me.cortex.voxy.client.core.AbstractRenderPipeline pipeline, Viewport<?> viewport, Matrix4f viewProjection, double camX, double camY, double camZ, int depthFunc) {
        lastFrameTilesDrawn = 0;
        var cfg = VoxyConfig.CONFIG;
        if (!cfg.isRenderingEnabled() || !cfg.distantTracks) {
            return;
        }
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.bakedLevel) {
            return;
        }
        if (this.units.isEmpty()) {
            return;
        }

        double maxDist = cfg.createRenderDistance(cfg.distantTrackMaxChunks) + 64;
        double maxDistSq = maxDist * maxDist;
        double handoffDistSq = SectionHandoff.distanceSquared();

        DistantShaders.forPipeline(pipeline, false).bind();
        DistantShaders.bindTextures();
        boolean curved = DistantShaders.uploadWorldCurvature(viewProjection, viewport);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(true);
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_ALWAYS, 3, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        int drawn = 0;
        long nowMs = System.currentTimeMillis();
        boolean occlusionDebug = DistantOcclusionDebug.isActive();
        try {
            for (MeshUnit unit : this.units) {
                double gdx = unit.gate.getX() + 0.5 - camX;
                double gdy = unit.gate.getY() + 0.5 - camY;
                double gdz = unit.gate.getZ() + 0.5 - camZ;
                double distSq = gdx * gdx + gdy * gdy + gdz * gdz;
                if (distSq > maxDistSq) {
                    continue;
                }
                var m = unit.mesh;
                boolean vanillaDraws = farthestDistanceSquared(unit, m, camX, camY, camZ) < handoffDistSq;
                if (occlusionDebug) {
                    boolean rawCompiled = mc.levelRenderer.isSectionCompiled(unit.gate);
                    if (rawCompiled) {
                        unit.lastCompiledMs = nowMs;
                    }
                    boolean compiled = nowMs - unit.lastCompiledMs < COMPILED_GRACE_MS;
                    DistantOcclusionDebug.logUnit(unit.ox, unit.oy, unit.oz, unit.bezier,
                            Math.sqrt(distSq), rawCompiled, compiled && !rawCompiled, vanillaDraws);
                }
                if (vanillaDraws) {
                    continue;
                }
                if (viewport != null && !m.prepareAt(viewport, unit.ox, unit.oy, unit.oz)) {
                    continue;
                }
                pipeline.staticMeshes.submit(pipeline, viewport, unit.mesh, curved);
                drawn++;
            }
            pipeline.staticMeshes.flush(pipeline, viewport);
        } finally {
            glBindVertexArray(0);
            glUseProgram(0);
            //Pipeline contract state (set by initDepthStencil, expected by every later pass)
            glStencilFunc(GL_EQUAL, 1, 0x1);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            lastFrameTilesDrawn = drawn;
        }
    }

    private static double farthestDistanceSquared(MeshUnit unit, DistantMesh mesh,
                                                  double camX, double camY, double camZ) {
        double dx = Math.max(Math.abs(unit.ox + mesh.minX - camX), Math.abs(unit.ox + mesh.maxX - camX));
        double dy = Math.max(Math.abs(unit.oy + mesh.minY - camY), Math.abs(unit.oy + mesh.maxY - camY));
        double dz = Math.max(Math.abs(unit.oz + mesh.minZ - camZ), Math.abs(unit.oz + mesh.maxZ - camZ));
        return dx * dx + dy * dy + dz * dz;
    }

    @Override
    public void onResourceReload() {
        // 重置已烘焙图版本，下一 tick 从当前轨道图重建模型与 UV。
        this.clearAll();
    }

    @SubscribeEvent
    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clearAll();
    }

    //Baking runs between frames, not inside the render hooks, where mid-pipeline GL state would
    //otherwise interfere with buffer setup.
    @SubscribeEvent
    public void onClientTick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        var cfg = VoxyConfig.CONFIG;
        if (mc.level == null || !cfg.isRenderingEnabled() || !cfg.distantTracks) {
            this.cancelBake();
            return;
        }
        this.maybeRebake(mc);
    }

    private void clearAll() {
        this.resourceGeneration++;
        this.cancelBake();
        LodPipelineHooks.distantTrackMeshesReady = false;
        closeUnits(this.units);
        nativeCandidates.clear();
        this.units.clear();
        straightUnits = Long2ObjectMaps.emptyMap();
        tileCount = 0;
        this.bakedLevel = null;
        this.checkedLevel = null;
        this.rebakePending = false;
        this.lastCheckMs = 0;
        this.graphStates.clear();
        this.lastVersion = 0;
        this.backstopArmed = false;
    }

    private static final class GraphState {
        final long checksum;
        boolean relevant;
        long checked;

        GraphState(long checksum) { this.checksum = checksum; }
    }

    private final Map<java.util.UUID, GraphState> graphStates = new HashMap<>();
    private long checkSerial;
    private long lastVersion;
    private long versionQuietSinceMs;
    private boolean backstopArmed;
    private static final long VERSION_QUIET_MS = 15000;

    private void maybeRebake(Minecraft mc) {
        if (this.rebuilding) return;
        if (this.pendingBake != null) {
            this.bakePending(mc);
            return;
        }
        var dimension = mc.level.dimension();
        boolean levelChanged = mc.level != this.bakedLevel;
        long now = System.currentTimeMillis();
        if (mc.level == this.checkedLevel && now - this.lastCheckMs < RECHECK_INTERVAL_MS) {
            return;
        }
        this.lastCheckMs = now;
        this.checkedLevel = mc.level;
        if (levelChanged) LodPipelineHooks.distantTrackMeshesReady = false;

        boolean relevantChanged = levelChanged || this.rebakePending;
        try {
            checkSerial++;
            for (TrackGraph graph : CreateClient.RAILWAYS.trackNetworks.values()) {
                long checksum = graph.getChecksum();
                GraphState state = graphStates.get(graph.id);
                if (state == null || state.checksum != checksum || levelChanged) {
                    // 已确定重建时，维度归属交给分帧解析，避免重复扫描全部节点。
                    relevantChanged |= state != null && state.relevant;
                    state = new GraphState(checksum);
                    if (!relevantChanged) {
                        for (TrackNodeLocation location : graph.getNodes()) {
                            if (dimension.equals(location.getDimension())) {
                                relevantChanged = true;
                                break;
                            }
                        }
                    }
                    graphStates.put(graph.id, state);
                }
                state.checked = checkSerial;
            }
            if (graphStates.size() != CreateClient.RAILWAYS.trackNetworks.size()) {
                var removed = graphStates.values().iterator();
                while (removed.hasNext()) {
                    GraphState state = removed.next();
                    if (state.checked == checkSerial) continue;
                    relevantChanged |= state.relevant;
                    removed.remove();
                }
            }
        } catch (RuntimeException e) {
            this.rebakePending |= relevantChanged;
            return; // graph 同步中，保留本轮已发现的变化并按间隔重试。
        }

        long version = CreateClient.RAILWAYS.version;
        if (version != this.lastVersion) {
            this.lastVersion = version;
            this.versionQuietSinceMs = now;
            if (!relevantChanged) {
                this.backstopArmed = true;
            }
        } else if (this.backstopArmed && now - this.versionQuietSinceMs >= VERSION_QUIET_MS) {
            this.backstopArmed = false;
            relevantChanged = true;
        }

        if (!relevantChanged) {
            return;
        }
        this.backstopArmed = false;
        this.rebakePending = true;
        this.bakePending(mc);
    }

    // 全图先确定弯道锚点，再去重直轨。完成分区后释放临时索引。
    private static final class Preparation {
        final Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
        final List<Turn> turns = new ArrayList<>();
        final java.util.ArrayDeque<PendingStraight> straights = new java.util.ArrayDeque<>();
        final java.util.Set<BlockPos> exclusion = new java.util.HashSet<>();
        final Map<Long, List<StraightBlock>> sections = new HashMap<>();
        int graphIndex, sample;
        BlockState state;
        BlockPos previous;
        boolean placed, fallback;
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        java.util.Iterator<TrackNodeLocation> nodes;
        java.util.Iterator<Map.Entry<BlockPos, BlockState>> entries;

        boolean advance(Minecraft mc, BakeTask task) {
            var dimension = task.level.dimension();
            int budget = 1024;
            while (graphIndex < task.graphs.size()) {
                if (--budget < 0) return false;
                TrackGraph graph = task.graphs.get(graphIndex);
                if (nodes == null) {
                    nodes = graph.getNodes().iterator();
                    task.states[graphIndex].relevant = false;
                }
                if (!nodes.hasNext()) {
                    nodes = null;
                    graphIndex++;
                    continue;
                }
                var location = nodes.next();
                if (!dimension.equals(location.getDimension())) continue;
                task.states[graphIndex].relevant = true;
                TrackNode node = graph.locateNode(location);
                if (node == null) continue;
                for (var connection : graph.getConnectionsFrom(node).entrySet()) {
                    TrackNode other = connection.getKey();
                    if (!dimension.equals(other.getLocation().getDimension())) {
                        continue;
                    }
                    TrackEdge edge = connection.getValue();
                    if (edge.isTurn()) {
                        //Both directions are stored; only the primary connection bakes
                        var bc = edge.getTurn();
                        if (bc != null && bc.isPrimary()) {
                            var turn = new Turn(graph, edge, bc);
                            turns.add(turn);
                            putAnchorBlock(mc, bc.bePositions.getFirst(), blocks);
                            putAnchorBlock(mc, bc.bePositions.getSecond(), blocks);
                            collectTurnExclusion(turn, exclusion);
                        }
                    } else if (node.getNetId() < other.getNetId()) {
                        straights.add(new PendingStraight(node, other, edge));
                    }
                }
            }
            while (!straights.isEmpty()) {
                if (budget <= 0) return false;
                var line = straights.getFirst();
                budget = sampleLine(line, budget);
            }
            if (entries == null) entries = blocks.entrySet().iterator();
            while (entries.hasNext()) {
                if (--budget < 0) return false;
                var entry = entries.next();
                BlockPos pos = entry.getKey();
                long key = BlockPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
                sections.computeIfAbsent(key, k -> new ArrayList<>()).add(new StraightBlock(pos, entry.getValue()));
                entries.remove();
            }
            task.sections = sections.entrySet().iterator();
            task.turns = turns.iterator();
            return true;
        }

        // 直线各轴单调，只需跳过连续重复方块。超长边按采样点拆分。
        private int sampleLine(PendingStraight line, int budget) {
            Vec3 from = line.node().getLocation().getLocation();
            Vec3 diff = line.other().getLocation().getLocation().subtract(from);
            double length = diff.length();
            int steps = Math.max(1, (int) Math.ceil(length / 0.4));
            if (sample == 0 && !fallback) {
                try {
                    state = length < 0.05 ? null : line.edge().getTrackMaterial().getBlock()
                            .defaultBlockState().setValue(TrackBlock.SHAPE, pickShape(diff));
                } catch (RuntimeException ignored) {
                    state = null;
                }
            }
            if (state == null) {
                straights.removeFirst();
                return budget - 1;
            }
            int end = Math.min(steps + 1, sample + budget * 3);
            budget -= (end - sample + 2) / 3;
            while (sample < end) {
                double t = (double) sample++ / steps;
                cursor.set(from.x + diff.x * t, from.y + diff.y * t, from.z + diff.z * t);
                if (cursor.equals(previous) || (!fallback && exclusion.contains(cursor))) continue;
                previous = cursor.immutable();
                blocks.putIfAbsent(previous, state);
                placed = true;
            }
            if (sample <= steps) return budget;

            // 两端都被弯道覆盖的短连接仍须保留。
            fallback = !placed;
            if (placed) straights.removeFirst();
            sample = 0;
            previous = null;
            placed = false;
            return budget;
        }
    }

    private void bakePending(Minecraft mc) {
        this.rebuilding = true;
        var level = mc.level;
        long generation = this.resourceGeneration;
        BakeTask task = this.pendingBake;
        try {
            if (task == null) {
                task = new BakeTask(level, generation);
                this.pendingBake = task;
            }
            if (!isCurrentBake(mc, task.level, task.generation) || !currentRailways(task)) {
                cancelBake();
                lastCheckMs = 0;
                return;
            }
            if (task.preparation != null) {
                if (!task.preparation.advance(mc, task)) return;
                task.preparation = null;
            }
            int checks = 16;
            int budget = MESH_ATTEMPTS_PER_TICK;
            while (this.pendingBake == task && this.isCurrentBake(mc, task.level, task.generation)
                    && this.currentRailways(task) && checks-- > 0 && budget > 0) {
                if (task.sections.hasNext()) {
                    var section = task.sections.next();
                    if (bakeSection(mc, section.getKey(), section.getValue(), task)) budget--;
                    task.sections.remove();
                } else if (task.turns.hasNext()) {
                    budget--;
                    this.bakeTurn(mc, task.turns.next().bc(), task.replacement);
                } else {
                    break;
                }
            }
            if (!this.isCurrentBake(mc, task.level, task.generation)) {
                LodPipelineHooks.distantTrackMeshesReady = false;
                this.cancelBake();
                return;
            }
            if (this.pendingBake != task || !this.currentRailways(task)) {
                this.cancelBake();
                this.lastCheckMs = 0;
                return;
            }
            if (task.sections.hasNext() || task.turns.hasNext()) return;
            // 跨 tick 的图只在完整接管前再核对一次；稳定帧不增加全图扫描。
            if (!this.graphsMatch(task)) {
                this.cancelBake();
                this.lastCheckMs = 0;
                return;
            }
            var previous = this.units;
            nativeCandidates.clear();
            this.units = task.replacement;
            straightUnits = task.straightUnits;
            this.pendingBake = null;
            this.bakedLevel = task.level;
            this.rebakePending = false;
            tileCount = this.units.size();
            LodPipelineHooks.distantTrackMeshesReady = !this.units.isEmpty();
            closeUnits(previous);
        } catch (Throwable failure) {
            this.cancelBake();
            // 从失败时起退避；清理或换世界仍由身份变化触发自然重试。
            if (this.isCurrentBake(mc, level, generation)) {
                this.lastCheckMs = System.currentTimeMillis();
            } else {
                LodPipelineHooks.distantTrackMeshesReady = false;
            }
            Logger.error("Distant track bake failed", failure);
        } finally {
            if (task != null && this.pendingBake != task && this.units != task.replacement) {
                closeUnits(task.replacement);
            }
            this.rebuilding = false;
        }
    }

    private boolean currentRailways(BakeTask task) {
        return CreateClient.RAILWAYS == task.railways && CreateClient.RAILWAYS.version == task.version;
    }

    private boolean graphsMatch(BakeTask task) {
        var networks = CreateClient.RAILWAYS.trackNetworks;
        if (networks.size() != task.graphs.size()) return false;
        for (int i = 0; i < task.graphs.size(); i++) {
            TrackGraph graph = task.graphs.get(i);
            if (networks.get(graph.id) != graph || graph.getChecksum() != task.states[i].checksum) return false;
        }
        return this.currentRailways(task);
    }

    private void cancelBake() {
        var task = this.pendingBake;
        this.pendingBake = null;
        // 回调重入时由外层 finally 回收，避免边烘焙边释放临时集合。
        if (task != null && !this.rebuilding) closeUnits(task.replacement);
    }

    private boolean isCurrentBake(Minecraft mc, net.minecraft.client.multiplayer.ClientLevel level, long generation) {
        return mc.level == level && this.resourceGeneration == generation;
    }

    private record Turn(TrackGraph graph, TrackEdge edge, com.simibubi.create.content.trains.track.BezierConnection bc) {}

    private record PendingStraight(TrackNode node, TrackNode other, TrackEdge edge) {}

    private record StraightBlock(BlockPos pos, BlockState state) {}

    private static void putAnchorBlock(Minecraft mc, BlockPos pos, Map<BlockPos, BlockState> out) {
        if (mc.level == null) {
            return;
        }
        BlockState state = mc.level.getBlockState(pos);
        if (state.getBlock() instanceof TrackBlock) {
            out.put(pos, state);
        }
    }

    //Blocks the curve passes through just inside each endpoint; straight edges skip these so a
    //straight-shaped block never overlaps the first bend. Kept tight (1.2 blocks) - wider reach
    //swallows short connector straights entirely.
    private static void collectTurnExclusion(Turn turn, java.util.Set<BlockPos> out) {
        double length = turn.edge().getLength();
        if (length < 0.5) {
            return;
        }
        double reach = Math.min(1.2, length / 2);
        for (double d = 0.4; d <= reach; d += 0.4) {
            double t = d / length;
            out.add(BlockPos.containing(turn.edge().getPosition(turn.graph(), t)));
            out.add(BlockPos.containing(turn.edge().getPosition(turn.graph(), 1.0 - t)));
        }
    }

    private static TrackShape pickShape(Vec3 diff) {
        if (Math.abs(diff.y) > 0.25) {
            Vec3 ascent = diff.y > 0 ? diff : diff.scale(-1);
            if (Math.abs(ascent.x) > Math.abs(ascent.z)) {
                return ascent.x > 0 ? TrackShape.AE : TrackShape.AW;
            }
            return ascent.z > 0 ? TrackShape.AS : TrackShape.AN;
        }
        double ax = Math.abs(diff.x), az = Math.abs(diff.z);
        if (ax < az * 0.1) {
            return TrackShape.ZO;
        }
        if (az < ax * 0.1) {
            return TrackShape.XO;
        }
        return (diff.x > 0) == (diff.z > 0) ? TrackShape.PD : TrackShape.ND;
    }

    private boolean bakeSection(Minecraft mc, long sectionKey, List<StraightBlock> blocks, BakeTask task) {
        var previous = bakedLevel == task.level ? straightUnits.get(sectionKey) : null;
        boolean same = previous != null && blocks.equals(previous.blocks);
        int[] lights = same ? previous.lights : new int[blocks.size()];
        try (var sampler = DistantLightSampler.batch(mc.level)) {
            for (int i = 0; i < blocks.size(); i++) {
                var pos = blocks.get(i).pos();
                int light = sampler.sample(pos.getX(), pos.getY(), pos.getZ());
                if (same && lights[i] == light) continue;
                if (same) {
                    lights = lights.clone();
                    same = false;
                }
                lights[i] = light;
            }
        }
        if (same) {
            previous.owners++;
            task.replacement.add(previous);
            task.straightUnits.put(sectionKey, previous);
            return false;
        }
        int sx = BlockPos.getX(sectionKey) << 4, sy = BlockPos.getY(sectionKey) << 4, sz = BlockPos.getZ(sectionKey) << 4;
        var dispatcher = mc.getBlockRenderer();
        float[] bounds = new float[blocks.size() * 6];
        var builder = new DistantMeshBuilder();
        try {
            int index = 0;
            for (StraightBlock entry : blocks) {
                builder.beginSegment();
                int light = lights[index];
                builder.blockModel(entry.state(), dispatcher.getBlockModel(entry.state()),
                        entry.pos().getX() - sx, entry.pos().getY() - sy, entry.pos().getZ() - sz,
                        DistantLightSampler.sky(light), DistantLightSampler.block(light), null);
                builder.endSegment(bounds, index++);
            }
            var mesh = builder.buildStatic();
            if (mesh != null) {
                BlockPos gate = new BlockPos(sx + 8, sy + 8, sz + 8);
                var unit = new MeshUnit(mesh, sx, sy, sz, gate, false, bounds);
                unit.blocks = blocks;
                unit.lights = lights;
                task.replacement.add(unit);
                task.straightUnits.put(sectionKey, unit);
            }
            return true;
        } finally {
            builder.discard();
        }
    }

    //Smooth bezier turns: replay the segment transforms with the material's partial models. The
    //transforms and BakedQuads are immutable assets; the emission path is entirely ours.
    private void bakeTurn(Minecraft mc, com.simibubi.create.content.trains.track.BezierConnection bc, List<MeshUnit> replacement) {
        BlockPos anchor = bc.bePositions.getFirst();
        //Sample both endpoints and lerp along the span - curve segments then shade plausibly even
        //when one end sits in a tunnel mouth
        int lightA, lightB;
        BlockPos far = bc.bePositions.getSecond();
        try (var lightSampler = DistantLightSampler.batch(mc.level)) {
            lightA = lightSampler.sample(anchor.getX(), anchor.getY(), anchor.getZ());
            lightB = lightSampler.sample(far.getX(), far.getY(), far.getZ());
        }
        var builder = new DistantMeshBuilder();
        try {
            var segments = bc.getBakedSegments();
            var girders = bc.hasGirder ? bc.getBakedGirders() : null;
            int rails = segments.length - 1;
            float[] bounds = new float[(rails + (girders == null ? 0 : girders.length - 1)) * 6];
            var holder = bc.getMaterial().getModelHolder();
            var tie = holder.tie().get();
            var left = holder.leftSegment().get();
            var right = holder.rightSegment().get();
            for (int i = 1; i < segments.length; i++) {
                builder.beginSegment();
                float frac = (float) i / (segments.length - 1);
                int sky = java.lang.Math.round(net.minecraft.util.Mth.lerp(frac, DistantLightSampler.sky(lightA), DistantLightSampler.sky(lightB)));
                int block = java.lang.Math.round(net.minecraft.util.Mth.lerp(frac, DistantLightSampler.block(lightA), DistantLightSampler.block(lightB)));
                builder.transformedModel(tie, segments.tieTransform[i].pose(), sky, block);
                builder.transformedModel(left, segments.railTransforms[i].getFirst().pose(), sky, block);
                builder.transformedModel(right, segments.railTransforms[i].getSecond().pose(), sky, block);
                builder.endSegment(bounds, i - 1);
            }
            if (girders != null) {
                var middle = AllPartialModels.GIRDER_SEGMENT_MIDDLE.get();
                var top = AllPartialModels.GIRDER_SEGMENT_TOP.get();
                var bottom = AllPartialModels.GIRDER_SEGMENT_BOTTOM.get();
                for (int i = 1; i < girders.length; i++) {
                    builder.beginSegment();
                    float frac = (float) i / (girders.length - 1);
                    int sky = java.lang.Math.round(net.minecraft.util.Mth.lerp(frac, DistantLightSampler.sky(lightA), DistantLightSampler.sky(lightB)));
                    int block = java.lang.Math.round(net.minecraft.util.Mth.lerp(frac, DistantLightSampler.block(lightA), DistantLightSampler.block(lightB)));
                    for (int side = 0; side < 2; side++) {
                        boolean first = side == 0;
                        builder.transformedModel(middle, girders.beams[i].get(first).pose(), sky, block);
                        for (int cap = 0; cap < 2; cap++) {
                            boolean isTop = cap == 0;
                            builder.transformedModel(isTop ? top : bottom, girders.beamCaps[i].get(isTop).get(first).pose(), sky, block);
                        }
                    }
                    builder.endSegment(bounds, rails + i - 1);
                }
            }
            var mesh = builder.buildStatic();
            if (mesh != null) {
                replacement.add(new MeshUnit(mesh, anchor.getX(), anchor.getY(), anchor.getZ(), anchor, true, bounds));
            }
        } finally {
            builder.discard();
        }
    }

    private static void closeUnits(List<MeshUnit> units) {
        for (MeshUnit unit : units) {
            try {
                unit.close();
            } catch (Throwable failure) {
                Logger.error("Freeing distant track mesh", failure);
            }
        }
    }
}
