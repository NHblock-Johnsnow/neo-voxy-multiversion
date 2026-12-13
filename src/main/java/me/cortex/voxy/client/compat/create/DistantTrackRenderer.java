package me.cortex.voxy.client.compat.create;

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
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
            this.mesh.free();
        }
    }

    private List<MeshUnit> units = new ArrayList<>();
    private long lastCheckMs;
    private net.minecraft.client.multiplayer.ClientLevel bakedLevel;
    private net.minecraft.client.multiplayer.ClientLevel checkedLevel;
    private boolean rebakePending;
    private boolean rebuilding;
    private long resourceGeneration;
    private static final int MESH_ATTEMPTS_PER_TICK = 2;
    private BakeTask pendingBake;

    private static final class BakeTask {
        final net.minecraft.client.multiplayer.ClientLevel level;
        final long generation;
        final Object railways = CreateClient.RAILWAYS;
        final long version = CreateClient.RAILWAYS.version;
        final List<TrackGraph> graphs = new ArrayList<>(CreateClient.RAILWAYS.trackNetworks.values());
        final long[] checksums = new long[this.graphs.size()];
        final List<MeshUnit> replacement = new ArrayList<>();
        java.util.Iterator<Map.Entry<Long, List<StraightBlock>>> sections;
        java.util.Iterator<Turn> turns;

        BakeTask(net.minecraft.client.multiplayer.ClientLevel level, long generation) {
            this.level = level;
            this.generation = generation;
            for (int i = 0; i < this.graphs.size(); i++) {
                this.checksums[i] = this.graphs.get(i).getChecksum();
            }
        }
    }

    //Diagnostics for /voxy debug trains
    public static volatile int tileCount;
    public static volatile int lastFrameTilesDrawn;

    @Override
    public void collectNativeDepth(NativeDepthProtection.Batch batch) {
        if (!VoxyConfig.CONFIG.distantTracks || Minecraft.getInstance().level != bakedLevel) return;
        for (int i = 0; i < units.size(); i++) {
            var unit = units.get(i);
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
        var transform = new Matrix4f();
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
                if (viewport != null && !DistantVisibility.isBoxVisible(viewport,
                        unit.ox + m.minX, unit.oy + m.minY, unit.oz + m.minZ,
                        unit.ox + m.maxX, unit.oy + m.maxY, unit.oz + m.maxZ)) {
                    continue;
                }
                DistantShaders.uploadTranslation(transform, viewProjection,
                        (float) (unit.ox - camX), (float) (unit.oy - camY), (float) (unit.oz - camZ), curved);
                unit.mesh.drawAt(viewport, unit.ox, unit.oy, unit.oz);
                drawn++;
            }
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
        this.units.clear();
        tileCount = 0;
        this.bakedLevel = null;
        this.checkedLevel = null;
        this.rebakePending = false;
        this.lastCheckMs = 0;
        this.graphStates.clear();
        this.lastVersion = 0;
        this.backstopArmed = false;
    }

    //Per-graph checksums from the last check, and whether each graph reaches into the baked dimension.
    //Relevance is only recomputed when that graph's checksum moved - the node scan is what checksums
    //exist to avoid.
    private final java.util.Map<java.util.UUID, long[]> graphStates = new java.util.HashMap<>();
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
            var seen = new java.util.HashSet<java.util.UUID>();
            for (TrackGraph graph : CreateClient.RAILWAYS.trackNetworks.values()) {
                long checksum = graph.getChecksum();
                var id = graph.id;
                seen.add(id);
                long[] state = this.graphStates.get(id);
                if (state == null || state[0] != checksum || levelChanged) {
                    boolean relevant = false;
                    for (TrackNodeLocation location : new ArrayList<>(graph.getNodes())) {
                        if (dimension.equals(location.getDimension())) {
                            relevant = true;
                            break;
                        }
                    }
                    boolean wasRelevant = state != null && state[1] != 0;
                    if (relevant || wasRelevant) {
                        relevantChanged = true;
                    }
                    this.graphStates.put(id, new long[]{checksum, relevant ? 1 : 0});
                }
            }
            var removed = this.graphStates.keySet().iterator();
            while (removed.hasNext()) {
                var id = removed.next();
                if (!seen.contains(id)) {
                    if (this.graphStates.get(id)[1] != 0) {
                        relevantChanged = true;
                    }
                    removed.remove();
                }
            }
        } catch (Throwable e) {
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

        private BakeTask prepareBake(Minecraft mc, ResourceKey<Level> dimension) {
        var task = new BakeTask(mc.level, this.resourceGeneration);
        //Global block map: edges meeting at a node would otherwise each bake their own differently
        //shaped model into the shared corner block (visible as a stray extra track piece)
        Map<BlockPos, BlockState> straightBlocks = new LinkedHashMap<>();
        List<Turn> turns = new ArrayList<>();
        List<PendingStraight> straights = new ArrayList<>();

        for (TrackGraph graph : task.graphs) {
            for (TrackNodeLocation location : new ArrayList<>(graph.getNodes())) {
                if (!dimension.equals(location.getDimension())) {
                    continue;
                }
                TrackNode node = graph.locateNode(location);
                if (node == null) {
                    continue;
                }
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
                            turns.add(new Turn(graph, edge, bc));
                        }
                    } else if (node.getNetId() < other.getNetId()) {
                        straights.add(new PendingStraight(node, other, edge));
                    }
                }
            }
        }

        for (Turn turn : turns) {
            var bc = turn.bc();
            putAnchorBlock(mc, bc.bePositions.getFirst(), straightBlocks);
            putAnchorBlock(mc, bc.bePositions.getSecond(), straightBlocks);
        }

        //Straight edges must not drop a straight-shaped block into the first bend of a bezier -
        //exclude the blocks the curve passes through near its endpoints
        var turnExclusion = new java.util.HashSet<BlockPos>();
        for (Turn turn : turns) {
            collectTurnExclusion(turn, turnExclusion);
        }
        for (PendingStraight straight : straights) {
            collectStraight(straight.node(), straight.other(), straight.edge(), straightBlocks, turnExclusion);
        }

        Map<Long, List<StraightBlock>> straightsBySection = new HashMap<>();
        for (var entry : straightBlocks.entrySet()) {
            BlockPos pos = entry.getKey();
            long key = BlockPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
            straightsBySection.computeIfAbsent(key, k -> new ArrayList<>()).add(new StraightBlock(pos, entry.getValue()));
        }
        task.sections = straightsBySection.entrySet().iterator();
        task.turns = turns.iterator();
        return task;
    }

    private void bakePending(Minecraft mc) {
        this.rebuilding = true;
        var level = mc.level;
        long generation = this.resourceGeneration;
        BakeTask task = this.pendingBake;
        try {
            if (task == null) {
                task = this.prepareBake(mc, mc.level.dimension());
                if (this.isCurrentBake(mc, task.level, task.generation) && this.currentRailways(task)) {
                    this.pendingBake = task;
                }
            }
            int budget = MESH_ATTEMPTS_PER_TICK;
            while (this.pendingBake == task && this.isCurrentBake(mc, task.level, task.generation)
                    && this.currentRailways(task) && budget-- > 0) {
                if (task.sections.hasNext()) {
                    var section = task.sections.next();
                    this.bakeSection(mc, section.getKey(), section.getValue(), task.replacement);
                    task.sections.remove();
                } else if (task.turns.hasNext()) {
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
            if (!this.isCurrentBake(mc, task.level, task.generation)) {
                LodPipelineHooks.distantTrackMeshesReady = false;
                this.cancelBake();
                return;
            }
            var previous = this.units;
            this.units = task.replacement;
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
            if (networks.get(graph.id) != graph || graph.getChecksum() != task.checksums[i]) return false;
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

    private static void collectStraight(TrackNode node, TrackNode other, TrackEdge edge, Map<BlockPos, BlockState> out, java.util.Set<BlockPos> exclusion) {
        Vec3 from = node.getLocation().getLocation();
        Vec3 to = other.getLocation().getLocation();
        Vec3 diff = to.subtract(from);
        double length = diff.length();
        if (length < 0.05) {
            return;
        }
        BlockState state;
        try {
            state = edge.getTrackMaterial().getBlock().defaultBlockState().setValue(TrackBlock.SHAPE, pickShape(diff));
        } catch (Throwable e) {
            return; //material without a block or a foreign shape set; skip this edge
        }
        //Dense sampling with dedup walks every block the line passes through, diagonals included;
        //putIfAbsent keeps corner blocks shared between edges from stacking two shapes
        var visited = new LinkedHashSet<BlockPos>();
        int steps = Math.max(1, (int) Math.ceil(length / 0.4));
        for (int i = 0; i <= steps; i++) {
            visited.add(BlockPos.containing(from.add(diff.scale((double) i / steps))));
        }
        //Fallback: a short connector straight fully inside two exclusion zones must still bake,
        //otherwise the span goes missing entirely
        boolean anyPlaced = false;
        for (BlockPos pos : visited) {
            if (!exclusion.contains(pos)) {
                out.putIfAbsent(pos, state);
                anyPlaced = true;
            }
        }
        if (!anyPlaced) {
            for (BlockPos pos : visited) {
                out.putIfAbsent(pos, state);
            }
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

    private void bakeSection(Minecraft mc, long sectionKey, List<StraightBlock> blocks, List<MeshUnit> replacement) {
        int sx = BlockPos.getX(sectionKey) << 4, sy = BlockPos.getY(sectionKey) << 4, sz = BlockPos.getZ(sectionKey) << 4;
        var dispatcher = mc.getBlockRenderer();
        float[] bounds = new float[blocks.size() * 6];
        var builder = new DistantMeshBuilder();
        try {
            try (var lightSampler = DistantLightSampler.batch(mc.level)) {
                int index = 0;
                for (StraightBlock entry : blocks) {
                    builder.beginSegment();
                    int light = lightSampler.sample(entry.pos().getX(), entry.pos().getY(), entry.pos().getZ());
                    builder.blockModel(entry.state(), dispatcher.getBlockModel(entry.state()),
                            entry.pos().getX() - sx, entry.pos().getY() - sy, entry.pos().getZ() - sz,
                            DistantLightSampler.sky(light), DistantLightSampler.block(light), null);
                    builder.endSegment(bounds, index++);
                }
            }
            var mesh = builder.build();
            if (mesh != null) {
                BlockPos gate = new BlockPos(sx + 8, sy + 8, sz + 8);
                replacement.add(new MeshUnit(mesh, sx, sy, sz, gate, false, bounds));
            }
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
            var mesh = builder.build();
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
