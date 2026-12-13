package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.commonImpl.compat.create.DistantTrainProtocol.ShapeBlock;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class CarriageMeshBaker {
    private CarriageMeshBaker() {}

    //Keep optional Create types behind a local guard as a second line of defence for stored meshes.
    private static final boolean CREATE_LOADED =
            net.neoforged.fml.ModList.get() != null && net.neoforged.fml.ModList.get().isLoaded("create");

    private record GridSlice(Map<BlockPos, BlockState> grid) implements net.minecraft.world.level.BlockAndTintGetter {
        @Override
        public BlockState getBlockState(BlockPos pos) {
            var state = this.grid.get(pos);
            return state != null ? state : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }

        @Override
        public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) {
            return this.getBlockState(pos).getFluidState();
        }

        @Override
        @Nullable
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public float getShade(net.minecraft.core.Direction direction, boolean shaded) {
            return 1.0f;
        }

        @Override
        public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
            return Minecraft.getInstance().level.getLightEngine();
        }

        @Override
        public int getBlockTint(BlockPos pos, net.minecraft.world.level.ColorResolver resolver) {
            var level = Minecraft.getInstance().level;
            if (level == null) {
                return 0xFFFFFF;
            }
            var cam = Minecraft.getInstance().gameRenderer.getMainCamera().getBlockPosition();
            return level.getBlockTint(cam, resolver);
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinBuildHeight() {
            return -64;
        }
    }

    public static final class BakedCarriage {
        public final DistantMesh mesh;

        BakedCarriage(DistantMesh mesh) {
            this.mesh = mesh;
        }

        public void close() {
            this.mesh.free();
        }
    }

    @Nullable
    public static BakedCarriage bake(List<ShapeBlock> blocks) {
        return bake(blocks, null);
    }

    //blockEntityData: per-pos ModelData recovered from captured block entities (copycat materials);
    //blocks whose look lives entirely in that data render nothing without it
    @Nullable
    public static BakedCarriage bake(List<ShapeBlock> blocks,
                                     @Nullable Map<BlockPos, net.neoforged.neoforge.client.model.data.ModelData> blockEntityData) {
        if (blocks.isEmpty()) {
            return null;
        }
        Map<BlockPos, BlockState> grid = new HashMap<>(blocks.size() * 2);
        for (var block : blocks) {
            grid.put(new BlockPos(block.x(), block.y(), block.z()), block.state());
        }

        var dispatcher = Minecraft.getInstance().getBlockRenderer();
        var builder = new DistantMeshBuilder();
        var cursor = new BlockPos.MutableBlockPos();
        var slice = new GridSlice(grid);
        var kineticTransform = new org.joml.Matrix4f();
        for (var entry : grid.entrySet()) {
            var state = entry.getValue();
            if (state.getRenderShape() != RenderShape.MODEL) {
                continue;
            }
            var pos = entry.getKey();
            builder.mark();
            try {
                //Tint through the grid slice: biome resolvers answer with the camera-position biome
                //colour (grass on a snowy-plains train is pale, not default green); -1 = no resolver.
                int tint = Minecraft.getInstance().getBlockColors().getColor(state, slice, pos, 0);
                var model = dispatcher.getBlockModel(state);
                var beData = blockEntityData == null ? null : blockEntityData.get(pos);
                if (beData == null && me.cortex.voxy.commonImpl.compat.CreateCopycatCompat.isCopycatState(state)) {
                    beData = me.cortex.voxy.commonImpl.compat.CreateCopycatCompat.materialFromContraptionNbt(state, null);
                }
                net.neoforged.neoforge.client.model.data.ModelData modelData;
                try {
                    modelData = model.getModelData(slice, pos, state,
                            beData != null ? beData : net.neoforged.neoforge.client.model.data.ModelData.EMPTY);
                } catch (Throwable t) {
                    modelData = beData != null ? beData : net.neoforged.neoforge.client.model.data.ModelData.EMPTY;
                }
                //Carriages move through the sky; bake at full skylight and dim per-draw
                boolean fullBlock = DistantFaceCulling.isFullBlock(state, slice, pos);
                builder.blockModel(state, model,
                        pos.getX(), pos.getY(), pos.getZ(), 15, 0,
                        direction -> {
                            var neighbor = grid.get(cursor.setWithOffset(pos, direction));
                            return fullBlock && DistantFaceCulling.isFullBlock(neighbor, slice, cursor);
                        }, tint == -1 ? 0xFFFFFF : tint, modelData);
                if (CREATE_LOADED && state.getBlock() instanceof com.simibubi.create.content.kinetics.base.IRotate rotate) {
                    if (state.getBlock() instanceof com.simibubi.create.content.contraptions.gantry.GantryCarriageBlock) {
                        KineticSnapshots.bakeGantryCarriage(builder, kineticTransform, state, pos,
                                pos.getX(), pos.getY(), pos.getZ(), 15, 0);
                    } else if (!KineticSnapshots.chunkVisible(model, state)) {
                        var axis = rotate.getRotationAxis(state);
                        float angleRad = (float) Math.toRadians(
                                com.simibubi.create.content.kinetics.base.KineticBlockEntityVisual
                                        .rotationOffset(state, axis, pos) % 360.0f);
                        kineticTransform.identity()
                                .translate(pos.getX(), pos.getY(), pos.getZ())
                                .translate(0.5f, 0.5f, 0.5f);
                        KineticSnapshots.rotateAboutAxis(kineticTransform, axis, angleRad);
                        kineticTransform.translate(-0.5f, -0.5f, -0.5f);
                        builder.transformedModel(model, kineticTransform, 15, 0);
                    }
                }
            } catch (Throwable ignored) {
                builder.rollback();
            }
        }

        DistantMesh mesh;
        try {
            mesh = builder.build();
        } catch (Throwable t) {
            builder.discard();
            me.cortex.voxy.common.Logger.error("Distant carriage bake failed for " + blocks.size() + " blocks", t);
            return null;
        }
        if (mesh == null) {
            me.cortex.voxy.common.Logger.error("Distant carriage bake produced no geometry from " + blocks.size() + " blocks");
            return null;
        }
        return new BakedCarriage(mesh);
    }
}
