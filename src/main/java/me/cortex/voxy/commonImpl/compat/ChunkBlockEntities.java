package me.cortex.voxy.commonImpl.compat;

import me.cortex.voxy.commonImpl.compat.ae2.Ae2Compat;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat;
import me.cortex.voxy.commonImpl.compat.mekanism.MekanismCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** 按调色板筛选区段，只查已有实体。采集回调可能改变实体表，不能持有它的迭代器。 */
public final class ChunkBlockEntities {
    private ChunkBlockEntities() {}

    public static List<BlockEntity> capture(LevelChunk chunk, LevelChunkSection target, int y) {
        if (!LittleTilesCompat.ENABLED && !Ae2Compat.ENABLED && !MekanismCompat.ENABLED && !DomumOrnamentumCompat.LOADED)
            return List.of();
        return collect(chunk, target, y, BlockState::hasBlockEntity, BlockEntity.class);
    }

    public static <T extends BlockEntity> List<T> collect(LevelChunk chunk, LevelChunkSection target, int y,
                                                          Predicate<BlockState> matches, Class<T> type) {
        if (chunk == null || chunk.getBlockEntities().isEmpty()) return List.of();
        var result = new ArrayList<T>();
        var pos = new BlockPos.MutableBlockPos();
        if (target != null) {
            scan(chunk, target, y, matches, type, pos, result);
        } else {
            int sy = chunk.getMinSection();
            for (var section : chunk.getSections()) scan(chunk, section, sy++, matches, type, pos, result);
        }
        return result;
    }

    private static <T extends BlockEntity> void scan(LevelChunk chunk, LevelChunkSection section, int sy,
                                                     Predicate<BlockState> matches, Class<T> type,
                                                     BlockPos.MutableBlockPos pos, List<T> result) {
        if (section == null || section.hasOnlyAir() || !section.maybeHas(matches)) return;
        var entities = chunk.getBlockEntities();
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = i >> 4 & 15, y = i >> 8;
            var state = section.getBlockState(x, y, z);
            if (!state.hasBlockEntity() || !matches.test(state)) continue;
            var entity = entities.get(pos.set(x0 + x, (sy << 4) + y, z0 + z));
            if (type.isInstance(entity) && pos.equals(entity.getBlockPos())) result.add(type.cast(entity));
        }
    }
}
