package me.cortex.voxy.commonImpl.compat.mekanism;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.block.state.BlockState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.List;

/** Mekanism 大型/特殊机器区段快照的 RocksDB 辅助表持久化编解码器。 */
public final class MekanismStore {
    public static final String TABLE = "mekanism_machines";
    private static final byte FORMAT = 1;
    private static final int MAX_ENTRIES = 4096;

    private MekanismStore() {}

    public static long key(int sx, int sy, int sz) {
        return BlockPos.asLong(sx, sy, sz);
    }

    public static void save(SectionStorage storage, MekanismCompat.SectionSnapshot snapshot) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return;
        try {
            long k = key(snapshot.sx(), snapshot.sy(), snapshot.sz());
            if (snapshot.entries().isEmpty()) storage.deleteAux(TABLE, k);
            else storage.putAux(TABLE, k, encode(snapshot));
        } catch (Throwable t) {
            Logger.error("Storing Mekanism LOD section", t);
        }
    }

    public static boolean clearIfPresent(SectionStorage storage, int sx, int sy, int sz) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return false;
        long k = key(sx, sy, sz);
        if (storage.getAux(TABLE, k) == null) return false;
        storage.deleteAux(TABLE, k);
        return true;
    }

    public static MekanismCompat.SectionSnapshot load(SectionStorage storage, int sx, int sy, int sz) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return null;
        try {
            return decode(storage.getAux(TABLE, key(sx, sy, sz)));
        } catch (Throwable t) {
            Logger.error("Reading Mekanism LOD section", t);
            return null;
        }
    }

    public static MekanismCompat.SectionSnapshot decode(byte[] bytes) {
        if (bytes == null || bytes.length < 19 || bytes[0] != FORMAT) return null;
        try {
            var in = new DataInputStream(new ByteArrayInputStream(bytes));
            in.readByte();
            int sx = in.readInt(), sy = in.readInt(), sz = in.readInt();
            int nbtSize = in.readInt();
            if (nbtSize <= 0 || nbtSize > 4 * 1024 * 1024) return null;
            byte[] nbtBytes = in.readNBytes(nbtSize);
            if (nbtBytes.length != nbtSize) return null;
            CompoundTag root = NbtIo.readCompressed(new ByteArrayInputStream(nbtBytes), NbtAccounter.unlimitedHeap());
            ListTag list = root.getList("states", 10);
            var palette = new ArrayList<BlockState>(list.size());
            for (int i = 0; i < list.size(); i++) {
                BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, list.getCompound(i)).result().orElse(null);
                if (state == null) return null;
                palette.add(state);
            }
            int count = in.readShort() & 0xFFFF;
            if (count > MAX_ENTRIES) return null;
            var entries = new ArrayList<MekanismCompat.MachineEntry>(count);
            long[] holders = new long[64];
            for (int i = 0; i < count; i++) {
                int localIndex = in.readShort() & 0xFFFF;
                short stateIdx = in.readShort();
                byte light = in.readByte();
                if (localIndex >= MAX_ENTRIES || stateIdx < 0 || stateIdx >= palette.size()) return null;
                holders[localIndex >>> 6] |= 1L << (localIndex & 63);
                entries.add(new MekanismCompat.MachineEntry(localIndex, stateIdx, light));
            }
            return new MekanismCompat.SectionSnapshot(sx, sy, sz, List.copyOf(palette), List.copyOf(entries), holders);
        } catch (Throwable t) {
            Logger.error("Decoding Mekanism LOD section", t);
            return null;
        }
    }

    private static byte[] encode(MekanismCompat.SectionSnapshot snapshot) throws Exception {
        var root = new CompoundTag();
        var list = new ListTag();
        for (BlockState state : snapshot.statePalette()) {
            list.add(BlockState.CODEC.encodeStart(NbtOps.INSTANCE, state)
                    .getOrThrow(err -> new IllegalStateException("Encoding Mekanism state: " + err)));
        }
        root.put("states", list);
        var nbtOut = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, nbtOut);
        byte[] nbtBytes = nbtOut.toByteArray();

        var bytes = new ByteArrayOutputStream(20 + nbtBytes.length + snapshot.entries().size() * 5);
        var out = new DataOutputStream(bytes);
        out.writeByte(FORMAT);
        out.writeInt(snapshot.sx());
        out.writeInt(snapshot.sy());
        out.writeInt(snapshot.sz());
        out.writeInt(nbtBytes.length);
        out.write(nbtBytes);
        out.writeShort(snapshot.statePalette().isEmpty() ? 0 : snapshot.entries().size());
        for (var e : snapshot.entries()) {
            out.writeShort(e.localIndex());
            out.writeShort(e.stateIdx());
            out.writeByte(e.light());
        }
        out.flush();
        return bytes.toByteArray();
    }
}
