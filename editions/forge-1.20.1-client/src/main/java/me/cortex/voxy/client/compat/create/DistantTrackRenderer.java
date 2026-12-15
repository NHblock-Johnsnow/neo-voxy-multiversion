package me.cortex.voxy.client.compat.create;

import com.simibubi.create.AllPartialModels;
import com.simibubi.create.CreateClient;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackShape;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBlockShader;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantTrackRenderer implements LodPipelineHooks.Renderer {
    public static final DistantTrackRenderer INSTANCE = new DistantTrackRenderer();
    private static final long RECHECK_MS = 5000;
    private List<MeshUnit> units = new ArrayList<>();
    private long lastCheck;
    private net.minecraft.client.multiplayer.ClientLevel bakedLevel;
    private net.minecraft.client.multiplayer.ClientLevel checkedLevel;
    private boolean rebuildPending;
    private boolean rebuilding;
    private long resourceGeneration;
    private static final int MESH_ATTEMPTS_PER_TICK = 2;
    private BakeTask pendingBake;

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

    private final class BakeTask {
        final net.minecraft.client.multiplayer.ClientLevel level;
        final long generation;
        final Object railways = CreateClient.RAILWAYS;
        final long version = CreateClient.RAILWAYS.version;
        final List<TrackGraph> graphs = new ArrayList<>(CreateClient.RAILWAYS.trackNetworks.values());
        final GraphState[] states = new GraphState[this.graphs.size()];
        final List<MeshUnit> replacement = new ArrayList<>();
        final java.util.Set<BlockPos> blocks = new java.util.HashSet<>();
        Preparation preparation = new Preparation();
        java.util.Iterator<Map.Entry<Long, List<TrackBlockAt>>> sections;
        java.util.Iterator<Turn> turns;

        BakeTask(net.minecraft.client.multiplayer.ClientLevel level, long generation) {
            this.level = level;
            this.generation = generation;
            for (int i = 0; i < this.graphs.size(); i++) {
                this.states[i] = graphStates.get(this.graphs.get(i).id);
            }
        }
    }

    private record MeshUnit(DistantMesh mesh, double x, double y, double z) {}
    private record Turn(TrackGraph graph, TrackEdge edge,
                        com.simibubi.create.content.trains.track.BezierConnection curve) {}
    private record Straight(TrackNode node, TrackNode other, TrackEdge edge) {}
    private record TrackBlockAt(BlockPos pos, BlockState state) {}

    private DistantTrackRenderer() {}

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !VoxyConfig.CONFIG.isRenderingEnabled() || !VoxyConfig.CONFIG.distantTracks) {
            // 地形仍需绑定空表，只在退出轨道渲染时清理。
            if (this.checkedLevel != null || this.rebuilding) this.clear();
            return;
        }
        if (this.rebuilding) return;
        if (this.pendingBake != null) {
            this.bakePending(mc);
            return;
        }
        long now = System.currentTimeMillis();
        boolean changedLevel = mc.level != this.bakedLevel;
        if (mc.level == this.checkedLevel && now - this.lastCheck < RECHECK_MS) return;
        this.lastCheck = now;
        this.checkedLevel = mc.level;
        if (changedLevel) me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
        var dimension = mc.level.dimension();
        boolean relevantChanged = changedLevel || this.rebuildPending;
        try {
            checkSerial++;
            for (TrackGraph graph : CreateClient.RAILWAYS.trackNetworks.values()) {
                long checksum = graph.getChecksum();
                GraphState state = graphStates.get(graph.id);
                if (state == null || state.checksum != checksum || changedLevel) {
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
            this.rebuildPending = true;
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
        this.rebuildPending = true;
        this.bakePending(mc);
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clear();
    }

    @Override
    public boolean hasContent() {
        return !this.units.isEmpty();
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.level != this.bakedLevel
                || !VoxyConfig.CONFIG.distantTracks || this.units.isEmpty()) return;
        double min = Math.max(16.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double minSq = min * min;
        double max = VoxyConfig.CONFIG.distantTrackMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantTrackMaxChunks * 16.0;
        double maxSq = max * max;
        Matrix4f transform = null;
        for (MeshUnit unit : this.units) {
            double dx = unit.x - viewport.cameraX;
            double dy = unit.y - viewport.cameraY;
            double dz = unit.z - viewport.cameraZ;
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance < minSq || distance > maxSq) continue;
            if (!unit.mesh.visible(viewport.frustum, dx, dy, dz)) continue;
            if (transform == null) {
                transform = new Matrix4f();
                pipeline.setupAndBindOpaque(viewport);
                DistantBlockShader.get(pipeline).bind();
                DistantBlockShader.bindTextures();
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(depthFunc);
                glDepthMask(true);
                glDisable(GL_CULL_FACE);
                glDisable(GL_BLEND);
                glEnable(GL_STENCIL_TEST);
                glStencilFunc(GL_EQUAL, 1, 0x1);
                glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            }
            transform.set(viewport.MVP).translate((float) dx, (float) dy, (float) dz);
            DistantBlockShader.uploadTransform(transform);
            unit.mesh.draw();
        }
        if (transform != null) {
            glBindVertexArray(0);
            glUseProgram(0);
            glStencilFunc(GL_EQUAL, 1, 0x1);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        }
    }

    private static final class Preparation {
        final Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
        final List<Turn> turns = new ArrayList<>();
        final java.util.ArrayDeque<Straight> straights = new java.util.ArrayDeque<>();
        final java.util.Set<BlockPos> exclusion = new java.util.HashSet<>();
        final Long2ObjectOpenHashMap<List<TrackBlockAt>> sections = new Long2ObjectOpenHashMap<>();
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
                        // 双向连接只烘焙主端。
                        var bc = edge.getTurn();
                        if (bc != null && bc.isPrimary()) {
                            var turn = new Turn(graph, edge, bc);
                            turns.add(turn);
                            putAnchor(mc, bc.bePositions.getFirst(), blocks);
                            putAnchor(mc, bc.bePositions.getSecond(), blocks);
                            collectCurveBlocks(turn, exclusion);
                        }
                    } else if (node.getNetId() < other.getNetId()) {
                        straights.add(new Straight(node, other, edge));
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
                sections.computeIfAbsent(key, k -> new ArrayList<>()).add(new TrackBlockAt(pos, entry.getValue()));
                entries.remove();
            }
            task.sections = sections.entrySet().iterator();
            task.turns = turns.iterator();
            return true;
        }

        // 直线各轴单调，只需跳过连续重复方块。超长边按采样点拆分。
        private int sampleLine(Straight line, int budget) {
            Vec3 from = line.node().getLocation().getLocation();
            Vec3 diff = line.other().getLocation().getLocation().subtract(from);
            double length = diff.length();
            int steps = Math.max(1, (int) Math.ceil(length / 0.4));
            if (sample == 0 && !fallback) {
                try {
                    state = length < 0.05 ? null : line.edge().getTrackMaterial().getBlock()
                            .defaultBlockState().setValue(TrackBlock.SHAPE, shape(diff));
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
                this.lastCheck = 0;
                return;
            }
            if (task.preparation != null) {
                if (!task.preparation.advance(mc, task)) return;
                task.preparation = null;
            }
            int budget = MESH_ATTEMPTS_PER_TICK;
            while (this.pendingBake == task && this.isCurrentBake(mc, task.level, task.generation)
                    && this.currentRailways(task) && budget-- > 0) {
                if (task.sections.hasNext()) {
                    var section = task.sections.next();
                    this.bakeSection(mc, section.getKey(), section.getValue(), task.replacement, task.blocks);
                    task.sections.remove();
                } else if (task.turns.hasNext()) {
                    this.bakeTurn(mc, task.turns.next().curve(), task.replacement);
                } else {
                    break;
                }
            }
            if (!this.isCurrentBake(mc, task.level, task.generation)) {
                me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
                this.cancelBake();
                return;
            }
            if (this.pendingBake != task || !this.currentRailways(task)) {
                this.cancelBake();
                this.lastCheck = 0;
                return;
            }
            if (task.sections.hasNext() || task.turns.hasNext()) return;
            // 跨 tick 的图只在完整接管前再核对一次；稳定帧不增加全图扫描。
            if (!this.graphsMatch(task)) {
                this.cancelBake();
                this.lastCheck = 0;
                return;
            }
            if (!this.isCurrentBake(mc, task.level, task.generation)) {
                me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
                this.cancelBake();
                return;
            }
            me.cortex.voxy.client.compat.distant.TrackLodReplacement.upload(task.blocks);
            if (!this.isCurrentBake(mc, task.level, task.generation) || !this.currentRailways(task)
                    || !this.graphsMatch(task)) {
                me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
                this.cancelBake();
                this.lastCheck = 0;
                return;
            }
            var previous = this.units;
            this.units = task.replacement;
            this.pendingBake = null;
            this.bakedLevel = task.level;
            this.rebuildPending = false;
            closeUnits(previous);
        } catch (Throwable failure) {
            this.cancelBake();
            // 从失败时起退避；清理或换世界仍由身份变化触发自然重试。
            if (this.isCurrentBake(mc, level, generation)) {
                this.lastCheck = System.currentTimeMillis();
            } else {
                me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
            }
            Logger.error("Distant Create track bake failed", failure);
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

    private static void putAnchor(Minecraft mc, BlockPos pos, Map<BlockPos, BlockState> blocks) {
        BlockState state = mc.level.getBlockState(pos);
        if (state.getBlock() instanceof TrackBlock) blocks.put(pos, state);
    }

    private static void collectCurveBlocks(Turn turn, java.util.Set<BlockPos> out) {
        double length = turn.edge.getLength();
        if (length < 0.5) return;
        double reach = Math.min(1.2, length / 2);
        for (double d = 0.4; d <= reach; d += 0.4) {
            out.add(BlockPos.containing(turn.edge.getPosition(turn.graph, d / length)));
            out.add(BlockPos.containing(turn.edge.getPosition(turn.graph, 1.0 - d / length)));
        }
    }

    private static TrackShape shape(Vec3 diff) {
        if (Math.abs(diff.y) > 0.25) {
            Vec3 ascent = diff.y > 0 ? diff : diff.scale(-1);
            if (Math.abs(ascent.x) > Math.abs(ascent.z)) return ascent.x > 0 ? TrackShape.AE : TrackShape.AW;
            return ascent.z > 0 ? TrackShape.AS : TrackShape.AN;
        }
        double x = Math.abs(diff.x), z = Math.abs(diff.z);
        if (x < z * 0.1) return TrackShape.ZO;
        if (z < x * 0.1) return TrackShape.XO;
        return (diff.x > 0) == (diff.z > 0) ? TrackShape.PD : TrackShape.ND;
    }

    private void bakeSection(Minecraft mc, long key, List<TrackBlockAt> blocks, List<MeshUnit> replacement, java.util.Set<BlockPos> replacementBlocks) {
        int sx = BlockPos.getX(key) << 4, sy = BlockPos.getY(key) << 4, sz = BlockPos.getZ(key) << 4;
        var builder = new DistantMesh.Builder(true);
        try {
            for (TrackBlockAt entry : blocks) {
                int light = LevelRenderer.getLightColor(mc.level, entry.pos.above());
                builder.blockModelLit(entry.state, mc.getBlockRenderer().getBlockModel(entry.state), entry.pos,
                        entry.pos.getX() - sx, entry.pos.getY() - sy, entry.pos.getZ() - sz,
                        light & 0xFFFF, light >>> 16 & 0xFFFF);
            }
            DistantMesh mesh = builder.build();
            if (mesh != null) {
                replacement.add(new MeshUnit(mesh, sx, sy, sz));
                for (TrackBlockAt entry : blocks) replacementBlocks.add(entry.pos);
            }
        } finally {
            builder.discard();
        }
    }

    private void bakeTurn(Minecraft mc, com.simibubi.create.content.trains.track.BezierConnection curve, List<MeshUnit> replacement) {
        BlockPos anchor = curve.bePositions.getFirst();
        BlockPos far = curve.bePositions.getSecond();
        int lightA = LevelRenderer.getLightColor(mc.level, anchor.above());
        int lightB = LevelRenderer.getLightColor(mc.level, far.above());
        var builder = new DistantMesh.Builder(true);
        try {
            var segments = curve.getBakedSegments();
            var holder = curve.getMaterial().getModelHolder();
            for (int i = 1; i < segments.length; i++) {
                float t = (float) i / (segments.length - 1);
                int block = Math.round(net.minecraft.util.Mth.lerp(t, lightA & 0xFFFF, lightB & 0xFFFF));
                int sky = Math.round(net.minecraft.util.Mth.lerp(t, lightA >>> 16 & 0xFFFF, lightB >>> 16 & 0xFFFF));
                builder.transformedModel(holder.tie().get(), segments.tieTransform[i].pose(), block, sky);
                builder.transformedModel(holder.leftSegment().get(), segments.railTransforms[i].getFirst().pose(), block, sky);
                builder.transformedModel(holder.rightSegment().get(), segments.railTransforms[i].getSecond().pose(), block, sky);
            }
            if (curve.hasGirder) {
                var girders = curve.getBakedGirders();
                for (int i = 1; i < girders.length; i++) {
                    float t = (float) i / (girders.length - 1);
                    int block = Math.round(net.minecraft.util.Mth.lerp(t, lightA & 0xFFFF, lightB & 0xFFFF));
                    int sky = Math.round(net.minecraft.util.Mth.lerp(t, lightA >>> 16 & 0xFFFF, lightB >>> 16 & 0xFFFF));
                    for (int side = 0; side < 2; side++) {
                        boolean first = side == 0;
                        builder.transformedModel(AllPartialModels.GIRDER_SEGMENT_MIDDLE.get(), girders.beams[i].get(first).pose(), block, sky);
                        for (int cap = 0; cap < 2; cap++) {
                            boolean top = cap == 0;
                            builder.transformedModel((top ? AllPartialModels.GIRDER_SEGMENT_TOP
                                    : AllPartialModels.GIRDER_SEGMENT_BOTTOM).get(),
                                    girders.beamCaps[i].get(top).get(first).pose(), block, sky);
                        }
                    }
                }
            }
            DistantMesh mesh = builder.build();
            if (mesh != null) replacement.add(new MeshUnit(mesh, anchor.getX(), anchor.getY(), anchor.getZ()));
        } finally {
            builder.discard();
        }
    }

    private static void closeUnits(List<MeshUnit> units) {
        for (MeshUnit unit : units) {
            try {
                unit.mesh.free();
            } catch (Throwable failure) {
                Logger.error("Freeing distant track mesh", failure);
            }
        }
    }

    @Override
    public void onResourceReload() {
        this.clear();
    }

    private void clear() {
        this.resourceGeneration++;
        this.cancelBake();
        me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
        closeUnits(this.units);
        this.units.clear();
        this.bakedLevel = null;
        this.checkedLevel = null;
        this.rebuildPending = false;
        this.graphStates.clear();
        this.lastVersion = 0;
        this.backstopArmed = false;
        this.lastCheck = 0;
    }
}
