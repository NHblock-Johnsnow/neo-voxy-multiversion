package me.cortex.voxy.commonImpl.compat.section;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.api.SectionModelProvider;
import me.cortex.voxy.api.SectionModelProvider.Material;
import me.cortex.voxy.api.SectionModelProvider.Model;
import me.cortex.voxy.api.SectionModelProvider.VertexSink;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.compat.section.ModelSection.Entry;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.neoforged.fml.loading.LoadingModList;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** Headless regression checks for the section storage contract, without a client or optional mods. */
public final class SectionModelsSmoke {
    private record TestModel(int color) implements Model {
        public byte[] encode() { return ByteBuffer.allocate(4).putInt(color).array(); }
        public void materials(Consumer<Material> sink) { sink.accept(new Material(Blocks.STONE.defaultBlockState(), color, false)); }
        public void emit(VertexSink sink) {}
    }

    private static final class Memory extends SectionStorage {
        final Map<Long, byte[]> data = new HashMap<>();
        int reads, writes;
        public boolean supportsAuxTable(String table) { return true; }
        public void putAux(String table, long key, byte[] bytes) { writes++; data.put(key, bytes); }
        public byte[] getAux(String table, long key) { reads++; return data.get(key); }
        public void deleteAux(String table, long key) { data.remove(key); }
        public int loadSection(WorldSection s) { throw new AssertionError(); }
        public void saveSection(WorldSection s) { throw new AssertionError(); }
        public void putIdMapping(int id, ByteBuffer data) { throw new AssertionError(); }
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { throw new AssertionError(); }
        public void iteratePositions(int level, LongConsumer callback) { throw new AssertionError(); }
        public void flush() {}
        public void close() {}
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        Bootstrap.bootStrap();
        me.cortex.voxy.client.compat.section.SectionShellSmoke.run();
        var sky = new net.minecraft.world.level.chunk.DataLayer();
        var lamp = new net.minecraft.world.level.chunk.DataLayer();
        var light = new SectionModels.Lights(sky, lamp);
        var pos = new net.minecraft.core.BlockPos(-1, -2, 16);
        check(light.at(null, pos) == 0); // Explicit darkness must not fall back to the previous frame.
        sky.set(15, 14, 0, 13);
        lamp.set(15, 14, 0, 6);
        check(light.at(null, pos) == 0xd6);
        System.out.println("Section shell smoke passed: distance, hysteresis, camera order, internal faces, boundaries, explicit darkness and queued light");
        record Linked(net.minecraft.core.BlockPos dependency) implements Model {
            public byte[] encode() { return new byte[0]; }
            public void materials(Consumer<Material> sink) {}
            public void emit(VertexSink sink) {}
            public Model resolve(Model parent) { return parent; }
        }
        long parentKey = ModelStorage.key(-1, -1, 1);
        var child = ModelSection.of(0, 0, 0, List.of(new Entry(1, 4, new Linked(pos))));
        var parent = ModelSection.of(-1, -1, 1, List.of(new Entry(0xe0f, 8, new TestModel(123))));
        check(child.dependencies().equals(Set.of(parentKey)) && child.resolved(k -> null) == child);
        var resolved = child.resolved(k -> k == parentKey ? parent : null);
        check(resolved.materials().equals(parent.materials()) && resolved.entries().getFirst().light() == 4);
        check(child.materials().isEmpty() && child.entries().getFirst().model() instanceof Linked);
        check(parent.resolved(k -> {throw new AssertionError();}) == parent);
        var local = ModelSection.of(-1, -1, 1, List.of(child.entries().getFirst(), parent.entries().getFirst()));
        check(local.resolved(k -> local).entries().getFirst().model().equals(new TestModel(123)));
        System.out.println("Section dependency smoke passed: absent, late, same-section, negative coordinates and raw snapshot isolation");
        var storage = new Memory();
        var blocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        var section = new LevelChunkSection(blocks, null);
        section.setBlockState(0, 0, 0, Blocks.STONE.defaultBlockState());
        section.setBlockState(15, 15, 15, Blocks.STONE.defaultBlockState());
        SectionModels.beginSection(storage, null, section, -1, -2, 3);
        check(SectionModels.activeHolders() == null && storage.reads == 0);
        var provider = new SectionModelProvider() {
            public Model capture(BlockEntity be) { throw new AssertionError(); }
            public Model decode(byte[] data) { return new TestModel(ByteBuffer.wrap(data).getInt()); }
        };
        var store = SectionModels.register(ResourceLocation.parse("test:blocks"), Set.of(Blocks.STONE), provider, () -> true);
        var updates = new ArrayList<ModelSection>();
        store.onUpdate((s, value) -> updates.add(value));
        long key = ModelStorage.key(-1, -2, 3);
        var entries = List.of(new Entry(4095, 0xf0, new TestModel(0x7f334455)), new Entry(0, 12, new TestModel(0x7f334455)));
        var first = store.update(storage, key, 1, old -> SectionModels.resolve(store, old, entries, section, -1, -2, 3));
        check(first.entries().size() == 2 && first.materials().size() == 1 && updates.size() == 1);
        byte[] disk = storage.data.get(key);
        var restored = store.decode(key, disk);
        check(restored.sx() == -1 && restored.sy() == -2 && restored.sz() == 3);
        check(first.entries().equals(restored.entries()) && restored.entries().getFirst().model() == restored.entries().getLast().model());
        var reopened = new Memory();
        reopened.data.put(key, disk);
        SectionModels.beginSection(reopened, null, section, -1, -2, 3);
        var mask = SectionModels.activeHolders();
        check(mask[0] == 1 && mask[63] == Long.MIN_VALUE && reopened.writes == 0);
        SectionModels.endSection();
        check(SectionModels.activeHolders() == null);
        store.baselineComplete(reopened);
        for (int i = 0; i < 1000; i++) SectionModels.beginSection(reopened, null, section, i, 0, 0);
        check(reopened.reads == 1);
        var edited = new Entry(0, 7, new TestModel(0x40aabbcc));
        var next = store.update(reopened, key, 5, old -> SectionModels.resolve(store, old, List.of(edited), section, -1, -2, 3));
        check(next.entries().size() == 2 && next.entries().getFirst().equals(edited));
        check(store.update(reopened, key, 2, old -> first) == next);
        check(store.baseline(reopened, key, disk) == next && reopened.writes == 1);
        section.setBlockState(15, 15, 15, Blocks.AIR.defaultBlockState());
        SectionModels.beginSection(reopened, null, section, -1, -2, 3);
        check(SectionModels.activeHolders()[63] == 0);
        SectionModels.endSection();
        section.setBlockState(0, 0, 0, Blocks.AIR.defaultBlockState());
        SectionModels.beginSection(reopened, null, section, -1, -2, 3);
        check(SectionModels.activeHolders() == null && reopened.data.isEmpty() && store.baseline(reopened, key, disk) == null);
        SectionModels.endSection();
        System.out.println("Section model smoke passed: no provider, dictionary, signed keys, masks, cold restore, pending BE, edits, stale captures, deletion and idle reads");
    }
}
