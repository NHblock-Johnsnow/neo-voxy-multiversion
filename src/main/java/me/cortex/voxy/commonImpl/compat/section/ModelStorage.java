package me.cortex.voxy.commonImpl.compat.section;

import me.cortex.voxy.api.SectionModelProvider;
import me.cortex.voxy.api.SectionModelProvider.Model;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Each provider owns a distinct auxiliary table, scoped by the current world storage. */
public final class ModelStorage {
    private static final int MAX_MODEL = 512 * 1024, MAX_SECTION = 16 * 1024 * 1024;
    public final String table;
    final Set<Block> hosts;
    final SectionModelProvider provider;
    private volatile BiConsumer<SectionStorage, ModelSection> listener;

    ModelStorage(String id, Set<Block> hosts, SectionModelProvider provider) {
        this.table = "models_v1_" + id;
        this.hosts = Set.copyOf(hosts);
        this.provider = Objects.requireNonNull(provider);
    }

    public boolean nativeLod() { return provider.nativeLod(); }
    public boolean zoomBoost() { return provider.zoomBoost(); }
    public int detailDistance() { return Math.max(0, provider.detailDistance()); }

    public void onUpdate(BiConsumer<SectionStorage, ModelSection> listener) { this.listener = listener; }
    void publish(SectionStorage storage, ModelSection section) {
        var sink = this.listener;
        if (sink != null) sink.accept(storage, section);
    }

    public static long key(int x, int y, int z) { return BlockPos.asLong(x, y, z); }

    // The renderer and the ingest index share immutable snapshots. Weak keys release closed worlds;
    // the value must never retain the storage, engine, level or block entities.
    private record Version(long sequence, ModelSection snapshot) {}
    private static final class Index {
        final ConcurrentHashMap<Long, Version> sections = new ConcurrentHashMap<>();
        volatile boolean complete;
    }
    private final Map<SectionStorage, Index> worlds = new WeakHashMap<>();

    private synchronized Index index(SectionStorage storage) {
        return worlds.computeIfAbsent(storage, ignored -> new Index());
    }

    public ModelSection baseline(SectionStorage storage, long key, byte[] data) {
        var value = index(storage).sections.computeIfAbsent(key, ignored -> {
            var section = decode(key, data);
            return section == null ? null : new Version(0, section);
        });
        return value == null || value.snapshot.entries().isEmpty() ? null : value.snapshot;
    }

    public void baselineComplete(SectionStorage storage) { index(storage).complete = true; }

    /** Serialize read/merge/write per key. Never overwrite a newer capture with a late worker. */
    ModelSection update(SectionStorage storage, long key, long sequence, UnaryOperator<ModelSection> merge) {
        if (!storage.supportsAuxTable(table)) return null;
        var index = index(storage);
        var result = index.sections.compute(key, (k, current) -> {
            if (current != null && sequence > 0 && current.sequence > sequence) return current;
            ModelSection old = current != null ? current.snapshot : index.complete ? null : decode(key, storage.getAux(table, key));
            ModelSection next = merge.apply(old);
            if (next == null) return null;
            if (next != old) write(storage, key, next);
            if (current == null || next != old) publish(storage, next);
            // Keep deletions until world close so a racing baseline read cannot resurrect them.
            return new Version(current == null ? sequence : Math.max(sequence, current.sequence), next);
        });
        return result == null ? null : result.snapshot;
    }

    /** Same-level engine replacement: fresh ingest on the new storage always wins. */
    public ModelSection carry(SectionStorage storage, ModelSection snapshot) {
        long key = key(snapshot.sx(), snapshot.sy(), snapshot.sz());
        return index(storage).sections.compute(key, (k, current) -> {
            if (current != null && current.sequence > 0) return current;
            if (storage.supportsAuxTable(table)) write(storage, key, snapshot);
            return new Version(0, snapshot);
        }).snapshot;
    }

    private void write(SectionStorage storage, long key, ModelSection section) {
        try {
            if (section.entries().isEmpty()) storage.deleteAux(table, key);
            else storage.putAux(table, key, encode(section));
        } catch (IOException e) {
            throw new UncheckedIOException("Saving section models " + table + " at " + key, e);
        }
    }

    static byte[] encode(ModelSection section) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            var ids = new HashMap<Model, Integer>();
            out.writeShort(section.entries().size());
            int total = 0;
            for (var entry : section.entries()) {
                out.writeShort(entry.index());
                out.writeByte(entry.light());
                Integer id = ids.get(entry.model());
                if (id != null) {
                    out.writeShort(id);
                    continue;
                }
                out.writeShort(ids.size());
                ids.put(entry.model(), ids.size());
                byte[] payload = entry.model().encode();
                if (payload.length > MAX_MODEL || (total += payload.length) > MAX_SECTION)
                    throw new IOException("Section model budget exceeded");
                out.writeInt(payload.length);
                out.write(payload);
            }
        }
        return bytes.toByteArray();
    }

    public ModelSection decode(long key, byte[] bytes) {
        if (bytes == null) return null;
        try (var in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(bytes)))) {
            int count = in.readUnsignedShort(), total = 0;
            if (count > 4096) throw new IOException("Invalid section length");
            var entries = new ArrayList<ModelSection.Entry>(count);
            var models = new ArrayList<Model>();
            for (int i = 0; i < count; i++) {
                int index = in.readUnsignedShort(), light = in.readUnsignedByte(), id = in.readUnsignedShort();
                if (id > models.size()) throw new IOException("Invalid model index");
                if (id == models.size()) {
                    int size = in.readInt();
                    if (size < 0 || size > MAX_MODEL || (total += size) > MAX_SECTION)
                        throw new IOException("Invalid model length");
                    var payload = new byte[size];
                    in.readFully(payload);
                    models.add(Objects.requireNonNull(provider.decode(payload)));
                }
                entries.add(new ModelSection.Entry(index, light, models.get(id)));
            }
            if (in.read() != -1) throw new IOException("Trailing section data");
            return ModelSection.of(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key), entries);
        } catch (IOException | RuntimeException e) {
            Logger.error("Reading section models " + table + " at " + key, e);
            return null;
        }
    }
}
