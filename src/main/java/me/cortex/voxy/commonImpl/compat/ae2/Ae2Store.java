package me.cortex.voxy.commonImpl.compat.ae2;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** AE2 线缆区段快照的 RocksDB 辅助表持久化编解码器。 */
public final class Ae2Store {
    public static final String TABLE = "ae2_cables";
    private static final byte FORMAT = 3;
    private static final int MAX_ENTRIES = 4096;

    private Ae2Store() {}

    public static long key(int sx, int sy, int sz) {
        return BlockPos.asLong(sx, sy, sz);
    }

    public static void save(SectionStorage storage, Ae2Compat.SectionSnapshot snapshot) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return;
        try {
            long k = key(snapshot.sx(), snapshot.sy(), snapshot.sz());
            if (snapshot.entries().isEmpty()) storage.deleteAux(TABLE, k);
            else storage.putAux(TABLE, k, encode(snapshot));
        } catch (Throwable t) {
            Logger.error("Storing AE2 LOD section", t);
        }
    }

    public static boolean clearIfPresent(SectionStorage storage, int sx, int sy, int sz) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return false;
        long k = key(sx, sy, sz);
        if (storage.getAux(TABLE, k) == null) return false;
        storage.deleteAux(TABLE, k);
        return true;
    }

    public static Ae2Compat.SectionSnapshot load(SectionStorage storage, int sx, int sy, int sz) {
        if (storage == null || !storage.supportsAuxTable(TABLE)) return null;
        try {
            return decode(storage.getAux(TABLE, key(sx, sy, sz)));
        } catch (Throwable t) {
            Logger.error("Reading AE2 LOD section", t);
            return null;
        }
    }

    public static Ae2Compat.SectionSnapshot decode(byte[] bytes) {
        if (bytes == null || bytes.length < 20 || bytes[0] != FORMAT) return null;
        try {
            var in = new DataInputStream(new ByteArrayInputStream(bytes));
            in.readByte();
            int sx = in.readInt(), sy = in.readInt(), sz = in.readInt();
            List<BlockState> facadePalette = readFacadePalette(in);
            if (facadePalette == null) return null;

            int partCount = in.readShort() & 0xFFFF;
            if (partCount > MAX_ENTRIES) return null;
            List<Item> partPalette = partCount == 0 ? List.of() : new ArrayList<>(partCount);
            for (int i = 0; i < partCount; i++) {
                ResourceLocation id = ResourceLocation.tryParse(in.readUTF());
                partPalette.add(id != null ? BuiltInRegistries.ITEM.getOptional(id).orElse(Items.AIR) : Items.AIR);
            }

            int count = in.readShort() & 0xFFFF;
            if (count > MAX_ENTRIES) return null;
            var entries = new ArrayList<Ae2Compat.CableEntry>(count);
            long[] holders = new long[64];
            for (int i = 0; i < count; i++) {
                int localIndex = in.readShort() & 0xFFFF;
                if (localIndex >= MAX_ENTRIES) return null;
                byte cableType = in.readByte(), connections = in.readByte(), parts = in.readByte(),
                        light = in.readByte(), colorId = in.readByte();
                int colorRgb = in.readInt();
                byte facadeMask = in.readByte();
                short[] facades = readMaskedShorts(in, facadeMask, (short) 0);
                short[] partItems = readMaskedShorts(in, parts, (short) -1);
                holders[localIndex >>> 6] |= 1L << (localIndex & 63);
                entries.add(new Ae2Compat.CableEntry(localIndex, cableType, connections, parts, light,
                        colorId, colorRgb, facadeMask, facades, partItems));
            }
            return new Ae2Compat.SectionSnapshot(sx, sy, sz, facadePalette,
                    partCount == 0 ? partPalette : List.copyOf(partPalette), List.copyOf(entries), holders);
        } catch (Throwable t) {
            Logger.error("Decoding AE2 LOD section", t);
            return null;
        }
    }

    private static List<BlockState> readFacadePalette(DataInputStream in) throws Exception {
        int nbtSize = in.readInt();
        if (nbtSize == 0) return List.of();
        if (nbtSize < 0 || nbtSize > 4 * 1024 * 1024) return null;
        byte[] nbtBytes = in.readNBytes(nbtSize);
        if (nbtBytes.length != nbtSize) return null;
        CompoundTag root = NbtIo.readCompressed(new ByteArrayInputStream(nbtBytes), NbtAccounter.unlimitedHeap());
        ListTag list = root.getList("facades", 10);
        var parsed = new ArrayList<BlockState>(list.size());
        for (int i = 0; i < list.size(); i++) {
            BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, list.getCompound(i)).result().orElse(null);
            if (state == null) return null;
            parsed.add(state);
        }
        return List.copyOf(parsed);
    }

    private static short[] readMaskedShorts(DataInputStream in, byte mask, short fill) throws Exception {
        if (mask == 0) return null;
        short[] arr = new short[6];
        if (fill != 0) Arrays.fill(arr, fill);
        for (int d = 0; d < 6; d++) {
            if ((mask & (1 << d)) != 0) arr[d] = in.readShort();
        }
        return arr;
    }

    private static byte[] encode(Ae2Compat.SectionSnapshot snapshot) throws Exception {
        byte[] nbtBytes = null;
        if (!snapshot.facadePalette().isEmpty()) {
            var root = new CompoundTag();
            var list = new ListTag();
            for (BlockState state : snapshot.facadePalette()) {
                list.add(BlockState.CODEC.encodeStart(NbtOps.INSTANCE, state)
                        .getOrThrow(err -> new IllegalStateException("Encoding AE2 facade state: " + err)));
            }
            root.put("facades", list);
            var nbtOut = new ByteArrayOutputStream();
            NbtIo.writeCompressed(root, nbtOut);
            nbtBytes = nbtOut.toByteArray();
        }

        int nbtLen = nbtBytes == null ? 0 : nbtBytes.length;
        var bytes = new ByteArrayOutputStream(24 + nbtLen + snapshot.entries().size() * 14);
        var out = new DataOutputStream(bytes);
        out.writeByte(FORMAT);
        out.writeInt(snapshot.sx());
        out.writeInt(snapshot.sy());
        out.writeInt(snapshot.sz());
        out.writeInt(nbtLen);
        if (nbtBytes != null) out.write(nbtBytes);
        out.writeShort(snapshot.partPalette().size());
        for (Item item : snapshot.partPalette()) out.writeUTF(BuiltInRegistries.ITEM.getKey(item).toString());
        out.writeShort(snapshot.entries().size());
        for (var e : snapshot.entries()) {
            out.writeShort(e.localIndex());
            out.writeByte(e.cableType());
            out.writeByte(e.connections());
            out.writeByte(e.parts());
            out.writeByte(e.light());
            out.writeByte(e.colorId());
            out.writeInt(e.colorRgb());
            out.writeByte(e.facadeMask());
            writeMaskedShorts(out, e.facadeMask(), e.facades(), (short) 0);
            writeMaskedShorts(out, e.parts(), e.partItems(), (short) -1);
        }
        out.flush();
        return bytes.toByteArray();
    }

    private static void writeMaskedShorts(DataOutputStream out, byte mask, short[] arr, short fallback) throws Exception {
        if (mask == 0) return;
        for (int d = 0; d < 6; d++) {
            if ((mask & (1 << d)) != 0) out.writeShort(arr != null ? arr[d] : fallback);
        }
    }
}
