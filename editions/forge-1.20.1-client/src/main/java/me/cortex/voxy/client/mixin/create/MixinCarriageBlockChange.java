package me.cortex.voxy.client.mixin.create;

import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import me.cortex.voxy.client.compat.create.CarriageSnapshotId;
import me.cortex.voxy.commonImpl.compat.create.CreateShapeRevision;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

@Mixin(value = CarriageContraptionEntity.class, remap = false)
public abstract class MixinCarriageBlockChange implements CarriageSnapshotId {
    @Unique private volatile CarriageSnapshotId.Cached voxy$cachedId;

    @Override
    public UUID voxy$snapshotId(UUID trainId, int index) {
        var cached = this.voxy$cachedId;
        if (cached != null && cached.index() == index && trainId.equals(cached.trainId())) return cached.id();
        UUID id = CarriageSnapshotId.create(trainId, index);
        this.voxy$cachedId = new CarriageSnapshotId.Cached(trainId, index, id);
        return id;
    }

    @Shadow public abstract Carriage getCarriage();

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate$StructureBlockInfo;)V",
            at = @At("RETURN"))
    private void voxy$blockChanged(BlockPos pos, StructureBlockInfo block, CallbackInfo ci) {
        if (this.getCarriage() instanceof CreateShapeRevision source) source.voxy$invalidateShape();
    }
}
