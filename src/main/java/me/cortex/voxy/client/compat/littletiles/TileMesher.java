package me.cortex.voxy.client.compat.littletiles;

import me.cortex.voxy.commonImpl.compat.littletiles.TileBoxes;
import java.util.Arrays;

/** 单个烘焙线程复用。稀疏块内按 X、Z、Y 排列，每块 8³ 格。 */
final class TileMesher {
    interface Faces {
        default boolean exceeded() { return false; }
        void face(int side, int plane, int u, int v, int width, int height, int material, int light);
    }

    private final int[][] pool = new int[256][];
    private int pooled;
    private final Grid first = new Grid(), second = new Grid();
    private Grid grid = first;
    private final int[] mask = new int[128 * 128];
    private final int[] starts = new int[128], ends = new int[128];
    private final int[] votes = new int[8];
    boolean[] translucent = new boolean[16];
    boolean[] nonOccluding = new boolean[16];

    void prepare(int count) {
        if (count <= translucent.length) return;
        translucent = new boolean[count];
        nonOccluding = new boolean[count];
    }

    void load(TileBoxes data) {
        grid = first;

        int offset = 0;
        for (int group : data.groups()) {
            long firstBox = data.boxes()[offset];
            // 整个宿主同材质时只保留一个值，内部六向均无需扫描。
            if (group >>> 12 == 1 && (firstBox & 0x3ffff) == 511 << 9) {
                int key = group & 4095;
                grid.add(key);
                grid.solid[key] = value(firstBox);
                offset++;
                continue;
            }
            int[] cells = grid.block(group & 4095);
            int end = offset + (group >>> 12);
            while (offset < end) {
                long box = data.boxes()[offset++];
                int start = (int) box & 511, w = ((int) box >> 9 & 7) + 1;
                int d = ((int) box >> 12 & 7) + 1, h = ((int) box >> 15 & 7) + 1;
                int value = value(box);
                for (int y = 0; y < h; y++) for (int z = 0; z < d; z++) {
                    int row = start + y * 64 + z * 8;
                    Arrays.fill(cells, row, row + w, value);
                }
            }
        }
    }

    private static int value(long box) {
        return (((int) (box >>> 18) + 1) << 8) | (int) (box >>> 50);
    }

    void release() {
        first.reset();
        second.reset();
        if (translucent.length > 4096) {
            translucent = new boolean[16];
            nonOccluding = new boolean[16];
        }
    }

    boolean reduce() {
        Grid next = grid == first ? second : first;
        next.reset();
        for (int b = 0; b < grid.count; b++) {
            int key = grid.used[b];
            int[] source = grid.blocks[key];
            int parent = (key >> 1) & 0x777;
            int start = (key & 1) * 4 + (key & 16) * 2 + (key & 256);
            if (source == null) {
                int solid = grid.solid[key];
                if (translucent[(solid >>> 8) - 1]) continue;
                int[] dst = next.block(parent);
                for (int y = 0; y < 4; y++) for (int z = 0; z < 4; z++) {
                    int row = start + 64 * y + 8 * z;
                    Arrays.fill(dst, row, row + 4, solid);
                }
                continue;
            }
            for (int i = 0; i < 64; i++) {
                int origin = (i & 3) * 2 + (i & 12) * 4 + (i & 48) * 8;
                int count = 0;
                for (int j = 0; j < 8; j++) {
                    int value = source[origin + (j & 1) + (j & 2) * 4 + (j & 4) * 16];
                    if (value != 0 && !translucent[(value >>> 8) - 1]) votes[count++] = value;
                }
                if (count == 0) continue;
                int winner = votes[0], best = 0;
                for (int j = 0; j < count; j++) {
                    int n = 1;
                    for (int k = j + 1; k < count; k++) {
                        if (votes[k] >>> 8 == votes[j] >>> 8) n++;
                    }
                    if (n > best || n == best && (votes[j] >>> 8) < (winner >>> 8)) {
                        winner = votes[j];
                        best = n;
                    }
                    if (best * 2 > count) break;
                }
                int local = (i & 3) + (i & 12) * 2 + (i & 48) * 4;
                next.block(parent)[start + local] = winner;
            }
        }
        grid = next;
        return grid.count != 0;
    }

    void emit(Faces faces) {
        Arrays.fill(starts, 128);
        Arrays.fill(ends, 0);
        for (int side = 0; side < 6; side++) {
            int axis = 2 - (side >> 1), u = axis == 0 ? 1 : 0, v = axis == 2 ? 1 : 2;
            int du = 1 << (u * 3), dv = 1 << (v * 3), dn = 1 << (axis * 3);
            int sign = (side & 1) == 0 ? -1 : 1;
            for (int slab = 0; slab < 16; slab++) {
                int head = grid.head[axis * 16 + slab];
                if (head == -1) continue;
                for (int layer = 0; layer < 8; layer++) {
                    int min = 128, max = -1;
                    int adj = layer + sign;
                    boolean border = (adj & 7) != adj;
                    for (int key = head; key != -1; key = grid.next[axis][key]) {
                        int[] block = grid.blocks[key];
                        if (block == null && !border) continue;
                        int other = border ? key + (sign << (axis * 4)) : key;
                        boolean outside = border && (slab + sign < 0 || slab + sign >= 16);
                        int[] neighbor = outside ? null : grid.blocks[other];
                        int a0 = grid.solid[key], b0 = outside ? 0 : grid.solid[other];
                        if (block == null && b0 != 0 && (a0 >>> 8 == b0 >>> 8 || !nonOccluding[(b0 >>> 8) - 1])) continue;
                        int x0 = (key >> (u * 4) & 15) * 8, y0 = (key >> (v * 4) & 15) * 8;
                        for (int y = 0; y < 8; y++) {
                            int row = y0 + y;
                            for (int x = 0; x < 8; x++) {
                                int base = y * dv + x * du;
                                int a = block == null ? a0 : block[base + layer * dn];
                                if (a == 0) continue;
                                int b = neighbor == null ? b0 : neighbor[base + (adj & 7) * dn];
                                if (b != 0 && ((a >>> 8) == (b >>> 8) || !nonOccluding[(b >>> 8) - 1])) continue;
                                mask[row * 128 + x0 + x] = a;
                                starts[row] = Math.min(starts[row], x0 + x);
                                ends[row] = Math.max(ends[row], x0 + x + 1);
                                min = Math.min(min, row);
                                max = Math.max(max, row);
                            }
                        }
                    }
                    if (max >= min && !merge(faces, side, slab * 8 + layer + (side & 1), min, max)) return;
                }
            }
        }
    }

    private boolean merge(Faces out, int side, int plane, int min, int max) {
        for (int y = min; y <= max; y++) {
            for (int x = starts[y]; x < ends[y]; x++) {
                int at = y * 128 + x, value = mask[at];
                if (value == 0) continue;
                int w = 1, h = 1;
                while (x + w < ends[y] && mask[at + w] == value) w++;
                rows: while (y + h <= max && x + w <= ends[y + h]) {
                    for (int j = 0; j < w; j++) if (mask[at + h * 128 + j] != value) break rows;
                    h++;
                }
                for (int j = 0; j < h; j++) Arrays.fill(mask, at + j * 128, at + j * 128 + w, 0);
                out.face(side, plane, x, y, w, h, (value >>> 8) - 1, value & 255);
                if (out.exceeded()) {
                    // 提前退出时清掉本切片尚未消费的行。
                    Arrays.fill(mask, y * 128, (max + 1) * 128, 0);
                    return false;
                }
                x += w - 1;
            }
            starts[y] = 128;
            ends[y] = 0;
        }
        return true;
    }

    private final class Grid {
        final int[] solid = new int[4096];
        Grid() { Arrays.fill(head, -1); }
        final int[][] blocks = new int[4096][];
        final int[] used = new int[4096], head = new int[48];
        final int[][] next = new int[3][4096];
        int count;

        void reset() {
            if (count == 0) return;
            for (int i = 0; i < count; i++) {
                int key = used[i];
                if (blocks[key] != null && pooled < pool.length) pool[pooled++] = blocks[key];
                blocks[key] = null;
                solid[key] = 0;
            }
            count = 0;
            Arrays.fill(head, -1);
        }

        int[] block(int key) {
            if (blocks[key] != null) return blocks[key];
            add(key);
            if (pooled == 0) return blocks[key] = new int[512];
            int[] cells = pool[--pooled];
            pool[pooled] = null;
            Arrays.fill(cells, 0);
            return blocks[key] = cells;
        }

        void add(int key) {
            used[count++] = key;
            for (int axis = 0; axis < 3; axis++) {
                int i = axis * 16 + (key >> (axis * 4) & 15);
                next[axis][key] = head[i];
                head[i] = key;
            }
        }
    }
}
