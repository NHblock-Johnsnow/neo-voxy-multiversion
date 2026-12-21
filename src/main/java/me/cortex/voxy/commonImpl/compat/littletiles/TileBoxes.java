package me.cortex.voxy.commonImpl.compat.littletiles;

import java.util.Arrays;

/** 每组对应一个宿主，局部坐标和尺寸按 X、Z、Y 排列。 */
public record TileBoxes(int[] groups, long[] boxes) {
    public static final TileBoxes EMPTY = new TileBoxes(new int[0], new long[0]);

    public long[] holders() {
        long[] bits = new long[64];
        for (int group : groups) bits[(group & 4095) >>> 6] |= 1L << (group & 63);
        return bits;
    }

    public boolean same(TileBoxes other) {
        return Arrays.equals(groups, other.groups) && Arrays.equals(boxes, other.boxes);
    }

    static long pack(int origin, int width, int depth, int height, int material, int light) {
        return origin | (width - 1) << 9 | (depth - 1) << 12 | (height - 1) << 15
                | Integer.toUnsignedLong(material) << 18 | (long) light << 50;
    }

    static boolean valid(long box, int materials) {
        if (box >>> 58 != 0 || (box >>> 18 & 0xffffffffL) >= materials) return false;
        for (int shift = 0; shift < 9; shift += 3) {
            if ((box >>> shift & 7) + (box >>> (shift + 9) & 7) >= 8) return false;
        }
        return true;
    }

    static final class Builder {
        final int[] cells = new int[512];
        private int[] groups = new int[8];
        private long[] boxes = new long[32];
        private int count, size;

        // 按 X、Z、Y 依次扩展，消费过的格子直接清零。
        void finishBlock(int holder, int light) {
            int start = size;
            for (int i = 0; i < 512; i++) {
                int id = cells[i];
                if (id == 0) continue;
                int w = 1, d = 1, h = 1;
                while ((i & 7) + w < 8 && cells[i + w] == id) w++;
                while ((i >> 3 & 7) + d < 8 && matches(i + d * 8, w, 1, id)) d++;
                while ((i >> 6) + h < 8 && matches(i + h * 64, w, d, id)) h++;
                for (int y = 0; y < h; y++) for (int z = 0; z < d; z++) {
                    int at = i + y * 64 + z * 8;
                    Arrays.fill(cells, at, at + w, 0);
                }
                append(pack(i, w, d, h, id - 1, light));
            }
            if (size != start) group(holder, size - start);
        }

        private boolean matches(int i, int width, int depth, int id) {
            for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
                if (cells[i + z * 8 + x] != id) return false;
            }
            return true;
        }

        void append(long box) {
            if (size == boxes.length) boxes = Arrays.copyOf(boxes, size * 2);
            boxes[size++] = box;
        }

        void group(int holder, int length) {
            if (count == groups.length) groups = Arrays.copyOf(groups, count * 2);
            groups[count++] = holder | length << 12;
        }

        TileBoxes finish() {
            return size == 0 ? EMPTY : new TileBoxes(Arrays.copyOf(groups, count), Arrays.copyOf(boxes, size));
        }
    }
}
