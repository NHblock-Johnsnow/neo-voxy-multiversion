package me.cortex.voxy.commonImpl.compat.littletiles;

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
import java.util.Arrays;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public final class LittleTilesStore {
    public static final String TABLE = "littletiles_sections";
    private static final byte FORMAT = 3;
    private static final int MAX_CELLS = 1 << 21;

    private LittleTilesStore() {}

    public static long key(int sx, int sy, int sz) {
        return BlockPos.asLong(sx, sy, sz);
    }

    public static boolean save(SectionStorage storage, LittleTilesCompat.SectionSnapshot snapshot) {
        try {
            if (snapshot.empty()) {
                storage.deleteAux(TABLE, key(snapshot.sx(), snapshot.sy(), snapshot.sz()));
                return true;
            }
            storage.putAux(TABLE, key(snapshot.sx(), snapshot.sy(), snapshot.sz()), encode(snapshot));
            return true;
        } catch (Exception t) {
            Logger.error("Storing LittleTiles LOD section", t);
            return false;
        }
    }

    public static LittleTilesCompat.SectionSnapshot load(SectionStorage storage, int sx, int sy, int sz) {
        try {
            var snapshot = decode(storage.getAux(TABLE, key(sx, sy, sz)));
            return snapshot != null && snapshot.sx() == sx && snapshot.sy() == sy && snapshot.sz() == sz ? snapshot : null;
        } catch (Exception t) {
            Logger.error("Reading LittleTiles LOD section", t);
            return null;
        }
    }

    private static byte[] encode(LittleTilesCompat.SectionSnapshot snapshot) throws Exception {
        var root = new CompoundTag();
        var states = new ListTag();
        for (var material : snapshot.materials()) {
            var tag = new CompoundTag();
            tag.put("state", BlockState.CODEC.encodeStart(NbtOps.INSTANCE, material.state())
                    .getOrThrow(error -> new IllegalStateException("Encoding LittleTiles state: " + error)));
            tag.putInt("color", material.color());
            states.add(tag);
        }
        root.put("materials", states);
        var data = snapshot.data();
        var bytes = new Payload(64 + data.groups().length * 4 + data.boxes().length * 8);
        var out = new DataOutputStream(bytes);
        out.writeInt(snapshot.sx());
        out.writeInt(snapshot.sy());
        out.writeInt(snapshot.sz());
        NbtIo.write(root, out);
        out.writeInt(data.groups().length);
        out.writeInt(data.boxes().length);
        for (int group : data.groups()) out.writeInt(group);
        for (long box : data.boxes()) out.writeLong(box);
        return bytes.encode();
    }

    // 直接压缩有效区间，省去整份原文复制。
    private static final class Payload extends ByteArrayOutputStream {
        Payload(int capacity) { super(capacity); }

        byte[] encode() { return compress(buf, count); }
    }

    // 版本、压缩标记、原始长度。压缩没有收益时直接存原文。
    private static byte[] compress(byte[] raw, int length) {
        byte[] encoded = new byte[length + 6];
        encoded[0] = FORMAT;
        java.nio.ByteBuffer.wrap(encoded).putInt(2, length);
        var compressor = new Deflater(Deflater.BEST_SPEED);
        try {
            compressor.setInput(raw, 0, length);
            compressor.finish();
            int size = compressor.deflate(encoded, 6, length);
            if (compressor.finished() && size < length) {
                encoded[1] = 1;
                return Arrays.copyOf(encoded, size + 6);
            }
            System.arraycopy(raw, 0, encoded, 6, length);
            return encoded;
        } finally {
            compressor.end();
        }
    }

    private static ByteArrayInputStream unpack(byte[] bytes) throws Exception {
        int length = java.nio.ByteBuffer.wrap(bytes).getInt(2);
        if (length < 20 || length > (256 << 20)) return null;
        if (bytes[1] == 0) return bytes.length == length + 6 ? new ByteArrayInputStream(bytes, 6, length) : null;
        if (bytes[1] != 1) return null;
        var inflater = new Inflater();
        try {
            inflater.setInput(bytes, 6, bytes.length - 6);
            byte[] raw = new byte[length];
            if (inflater.inflate(raw) != length || !inflater.finished() || inflater.getRemaining() != 0) return null;
            return new ByteArrayInputStream(raw);
        } finally {
            inflater.end();
        }
    }

    public static LittleTilesCompat.SectionSnapshot decode(byte[] bytes) {
        if (bytes == null || bytes.length < 18 || bytes[0] < 1 || bytes[0] > FORMAT) return null;
        try {
            boolean legacy = bytes[0] < FORMAT;
            var source = legacy ? new ByteArrayInputStream(bytes, 1, bytes.length - 1) : unpack(bytes);
            if (source == null) return null;
            var in = new DataInputStream(source);
            int sx = in.readInt(), sy = in.readInt(), sz = in.readInt();
            CompoundTag root;
            if (legacy) {
                int length = in.readInt();
                if (length < 0 || length > in.available()) return null;
                root = NbtIo.readCompressed(new ByteArrayInputStream(in.readNBytes(length)), NbtAccounter.create(256L << 20));
            } else {
                root = NbtIo.read(in, NbtAccounter.create(256L << 20));
            }
            var list = root.getList("materials", 10);
            var materials = new ArrayList<LittleTilesCompat.Material>(list.size());
            for (int i = 0; i < list.size(); i++) {
                var tag = list.getCompound(i);
                if (!tag.contains("state")) return null;
                var state = BlockState.CODEC.parse(NbtOps.INSTANCE, tag.get("state")).result()
                        .orElse(net.minecraft.world.level.block.Blocks.WHITE_CONCRETE.defaultBlockState());
                materials.add(new LittleTilesCompat.Material(state, tag.getInt("color")));
            }
            var data = legacy ? legacy(in, bytes[0], materials.size()) : readBoxes(in, materials.size());
            if (data == null) return null;
            return new LittleTilesCompat.SectionSnapshot(sx, sy, sz, materials, data, data.holders());
        } catch (Exception e) {
            Logger.error("Reading LittleTiles LOD section", e);
            return null;
        }
    }

    private static TileBoxes readBoxes(DataInputStream in, int materials) throws java.io.IOException {
        int groups = in.readInt(), count = in.readInt();
        if (groups <= 0 || groups > 4096 || count < groups || count > groups * 512
                || in.available() != groups * 4 + count * 8) return null;
        int[] headers = new int[groups];
        int last = -1, total = 0;
        for (int i = 0; i < groups; i++) {
            int group = in.readInt(), length = group >>> 12;
            if ((group & 4095) <= last || length == 0 || length > 512) return null;
            last = group & 4095;
            headers[i] = group;
            total += length;
        }
        if (total != count) return null;
        long[] boxes = new long[count];
        for (int i = 0; i < count; i++) {
            boxes[i] = in.readLong();
            if (!TileBoxes.valid(boxes[i], materials)) return null;
        }
        return new TileBoxes(headers, boxes);
    }

    // 旧格式按全区段坐标排列，先按宿主重排再局部合盒。
    private static TileBoxes legacy(DataInputStream in, int version, int materials) throws java.io.IOException {
        int count = in.readInt();
        if (count <= 0 || count > MAX_CELLS || in.available() != count * (version == 1 ? 7 : 9)) return null;
        long[] cells = new long[count];
        for (int i = 0; i < count; i++) {
            int c = in.readInt();
            int m = version == 1 ? in.readUnsignedShort() : in.readInt();
            int light = in.readUnsignedByte();
            if (m < 0 || m >= materials || (c & ~0x1fffff) != 0) return null;
            int holder = (c >> 3 & 15) | (c >> 6 & 240) | (c >> 9 & 3840);
            int local = (c & 7) | (c >> 4 & 56) | (c >> 8 & 448);
            cells[i] = (long) holder << 49 | (long) local << 40 | (long) light << 32 | m;
        }
        Arrays.sort(cells);
        var builder = new TileBoxes.Builder();
        int last = -1, light = 0;
        for (long cell : cells) {
            int holder = (int) (cell >>> 49);
            if (last != holder && last >= 0) builder.finishBlock(last, light);
            last = holder;
            light = (int) (cell >>> 32) & 255;
            builder.cells[(int) (cell >>> 40) & 511] = (int) cell + 1;
        }
        builder.finishBlock(last, light);
        return builder.finish();
    }
}
