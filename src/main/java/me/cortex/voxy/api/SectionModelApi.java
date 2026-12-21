package me.cortex.voxy.api;

import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.create.SectionReingestQueue;
import me.cortex.voxy.client.compat.section.SectionModelRenderer;
import me.cortex.voxy.commonImpl.compat.section.SectionModels;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.common.NeoForge;

import java.util.Set;

/** Client only. Register once during FMLClientSetupEvent.enqueueWork, before opening a world. */
public final class SectionModelApi {
    private SectionModelApi() {}

    public static void register(ResourceLocation id, Set<Block> hosts, SectionModelProvider provider) {
        var store = SectionModels.register(id, hosts, provider, Minecraft.getInstance()::isSameThread);
        var renderer = new SectionModelRenderer(store);
        store.onUpdate(renderer::accept);
        NeoForge.EVENT_BUS.register(renderer);
        LodPipelineHooks.register(renderer);
        LodPipelineHooks.registerTranslucent(renderer);
    }

    /** Coalesced per section, without loading chunks. Call on the client thread after an edit. */
    public static void changed(ClientLevel level, BlockPos pos) {
        var mc = Minecraft.getInstance();
        if (mc.isSameThread() && level == mc.level) SectionReingestQueue.scheduleSection(level, pos);
    }
}
