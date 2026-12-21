package me.cortex.voxy.client.compat.littletiles;

import me.cortex.voxy.commonImpl.compat.littletiles.TileBoxes;
import java.util.Arrays;

/** 单个烘焙线程复用。稀疏块内按 X、Z、Y 排列，每块 8³ 格。 */
final class TileMesher {
    interface Faces {
        void face(int side, int plane, int u, int v, int width, int height, int material, int light);
    }

    private final Grid first = new Grid(), second = new Grid();
    private Grid grid = first;
    private final int[] mask = new int[128 * 128];
    private final int[] starts = new int[128], ends = new int[128];
    private final int[] votes = new int[8];
    private boolean[] translucent;
    private boolean[] nonOccluding;

    void load(TileBoxes data, boolean[] translucent, boolean[] nonOccluding) {
        this.translucent = translucent;
        this.nonOccluding = nonOccluding;
        grid = first;
        grid.reset();
        int offset = 0;
        for (int group : data.groups()) {
            long firstBox = data.boxes()[offset];
            // 整个宿主同材质时只保留一个值，内部六向均无需扫描。
            if (group >>> 12 == 1 && (firstBox & 0x3ffff) == 511 << 9) {
                grid.add(group & 4095, new int[]{value(firstBox)});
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
        translucent = null;
        nonOccluding = null;
    }

    boolean reduce() {
        Grid next = grid == first ? second : first;
        next.reset();
        for (int b = 0; b < grid.count; b++) {
            int key = grid.used[b];
            int[] source = grid.blocks[key];
            int parent = (key >> 1) & 0x777;
            int start = (key & 1) * 4 + (key & 16) * 2 + (key & 256);
            if (source.length == 1) {
                if (translucent[(source[0] >>> 8) - 1]) continue;
                int[] dst = next.block(parent);
                for (int y = 0; y < 4; y++) for (int z = 0; z < 4; z++) {
                    int row = start + 64 * y + 8 * z;
                    Arrays.fill(dst, row, row + 4, source[0]);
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
                        int[] block = grid.blocks[key], neighbor = block;
                        if (border) neighbor = slab + sign < 0 || slab + sign >= 16 ? null
                                : grid.blocks[key + (sign << (axis * 4))];
                        if (block.length == 1 && (!border || neighbor != null && neighbor.length == 1
                                && (block[0] >>> 8 == neighbor[0] >>> 8 || !nonOccluding[(neighbor[0] >>> 8) - 1]))) continue;
                        int x0 = (key >> (u * 4) & 15) * 8, y0 = (key >> (v * 4) & 15) * 8;
                        for (int y = 0; y < 8; y++) {
                            int row = y0 + y;
                            for (int x = 0; x < 8; x++) {
                                int base = y * dv + x * du;
                                int a = block[block.length == 1 ? 0 : base + layer * dn];
                                if (a == 0) continue;
                                int b = neighbor == null ? 0 : neighbor[neighbor.length == 1 ? 0 : base + (adj & 7) * dn];
                                if (b != 0 && ((a >>> 8) == (b >>> 8) || !nonOccluding[(b >>> 8) - 1])) continue;
                                mask[row * 128 + x0 + x] = a;
                                starts[row] = Math.min(starts[row], x0 + x);
                                ends[row] = Math.max(ends[row], x0 + x + 1);
                                min = Math.min(min, row);
                                max = Math.max(max, row);
                            }
                        }
                    }
                    if (max >= min) merge(faces, side, slab * 8 + layer + (side & 1), min, max);
                }
            }
        }
    }

    private void merge(Faces out, int side, int plane, int min, int max) {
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
                x += w - 1;
            }
            starts[y] = 128;
            ends[y] = 0;
        }
    }

    private static final class Grid {
        final int[][] blocks = new int[4096][];
        final int[] used = new int[4096], head = new int[48];
        final int[][] next = new int[3][4096];
        int count;

        void reset() {
            for (int i = 0; i < count; i++) blocks[used[i]] = null;
            count = 0;
            Arrays.fill(head, -1);
        }

        int[] block(int key) {
            if (blocks[key] != null) return blocks[key];
            return add(key, new int[512]);
        }

        int[] add(int key, int[] values) {
            used[count++] = key;
            for (int axis = 0; axis < 3; axis++) {
                int i = axis * 16 + (key >> (axis * 4) & 15);
                next[axis][key] = head[i];
                head[i] = key;
            }
            return blocks[key] = values;
        }
    }
}
