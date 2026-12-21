package me.cortex.voxy.client.compat;

import me.cortex.voxy.client.compat.sable.SableNativeDepthProtection;
import me.cortex.voxy.client.compat.create.DistantMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.joml.FrustumIntersection;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector4f;

import static org.lwjgl.opengl.GL45C.*;

/** 只在模型投影区域恢复近景深度，保留前后方地形的淡入。 */
public final class NativeDepthProtection {

    private NativeDepthProtection() {}

    private static final Batch MODELS = new Batch();
    private static final Prepared TERRAIN_PASS = new Prepared();

    public static void restore(Viewport<?> viewport, FullscreenBlit setup, float fadeStart) {
        TERRAIN_PASS.begin(viewport);
        if (ShipBorne.anyShipPresent()) SableNativeDepthProtection.collect(TERRAIN_PASS, viewport, fadeStart);
        MODELS.begin(viewport, fadeStart, TERRAIN_PASS.nativeMvp);
        try {
            LodPipelineHooks.collectNativeDepth(MODELS);
            MODELS.flush();
        } finally {
            if (MODELS.started) glUniform1i(10, 0);
        }
        if (TERRAIN_PASS.isEmpty()) return;
        boolean scissorEnabled = glIsEnabled(GL_SCISSOR_TEST);
        glGetIntegerv(GL_SCISSOR_BOX, TERRAIN_PASS.scissor);
        try {
            TERRAIN_PASS.draw(setup, -1, -1, scissorEnabled, TERRAIN_PASS.scissor);
        } finally {
            int[] scissor = TERRAIN_PASS.scissor;
            glScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
            if (!scissorEnabled) glDisable(GL_SCISSOR_TEST);
        }
    }

    /** 随远景候选集一起更新，仅保留相机在下次刷新前可能看到的近景区段。 */
    public static final class Candidates<T> {
        private final java.util.ArrayList<T> entries = new java.util.ArrayList<>();
        private int distance;
        private int revision;
        private boolean valid;

        public boolean refresh(Batch batch, int revision) {
            if (valid && revision == this.revision && !needsRefresh()
                    && Math.abs(batch.camX - x) <= 32 && Math.abs(batch.camZ - z) <= 32) return false;
            reset(batch.camX, batch.camZ, 32);
            this.revision = revision;
            valid = true;
            return true;
        }

        private double x, z, reach;

        public boolean needsRefresh() {
            return distance != Minecraft.getInstance().options.getEffectiveRenderDistance();
        }

        public void reset(double x, double z, int movement) {
            clear();
            distance = Minecraft.getInstance().options.getEffectiveRenderDistance();
            this.x = x;
            this.z = z;
            reach = distance * 16.0 + 24 + movement;
        }

        public void offer(T entry, int sx, int sz) {
            if (Math.abs(sx * 16.0 + 8 - x) <= reach && Math.abs(sz * 16.0 + 8 - z) <= reach) entries.add(entry);
        }

        public void remove(T entry) { entries.remove(entry); }
        public void clear() { entries.clear(); valid = false; }
        public int size() { return entries.size(); }
        public T get(int index) { return entries.get(index); }
    }

    /** 静态模型和实体共用相机相对坐标，每批最多提交64个包围盒。 */
    public static final class Batch {
        private final java.nio.FloatBuffer boxes = org.lwjgl.BufferUtils.createFloatBuffer(64 * 8);
        private final float[] projection = new float[16];
        private final int[] holderRows = new int[256];
        private final FrustumIntersection frustum = new FrustumIntersection();
        private double camX, camY, camZ, startSq, reach;
        private double ox, oy, oz;
        private int count;
        private boolean started;

        private void begin(Viewport<?> view, float start, Matrix4f mvp) {
            camX = view.cameraX;
            camY = view.cameraY;
            camZ = view.cameraZ;
            startSq = (double) start * start;
            reach = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0 + 24;
            frustum.set(mvp);
            mvp.get(projection);
            count = 0;
            started = false;
        }

        public boolean section(int sx, int sy, int sz) {
            return section(sx, sy, sz, false);
        }

        public boolean section(int sx, int sy, int sz, boolean extended) {
            ox = sx * 16.0 - camX;
            oz = sz * 16.0 - camZ;
            if (Math.abs(ox + 8) > reach || Math.abs(oz + 8) > reach) return false;
            oy = sy * 16.0 - camY;
            // 跨区段模型使用自身边界剔除。
            return (extended || visible(ox - 4, oy - 4, oz - 4, ox + 20, oy + 20, oz + 20)) && SectionHandoff.vanillaOwns(sx, sy, sz);
        }

        private boolean visible(double x0, double y0, double z0, double x1, double y1, double z1) {
            double dx = Math.max(Math.abs(x0), Math.abs(x1));
            double dy = Math.max(Math.abs(y0), Math.abs(y1));
            double dz = Math.max(Math.abs(z0), Math.abs(z1));
            return dx * dx + dy * dy + dz * dz > startSq && frustum.testAab(
                    (float) x0, (float) y0, (float) z0, (float) x1, (float) y1, (float) z1);
        }

        public void blocks(long key, int[] pairs) {
            if (!section(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key))) return;
            for (int i = 0; i < pairs.length; i += 2) block(pairs[i]);
        }

        public void holders(long[] bits) {
            if (bits == null || bits.length != 64) return;
            boolean any = false;
            for (int i = 0; i < 64; i++) {
                long word = bits[i];
                int rowBase = i << 2;
                int r0 = (int) (word & 0xFFFFL);
                int r1 = (int) ((word >>> 16) & 0xFFFFL);
                int r2 = (int) ((word >>> 32) & 0xFFFFL);
                int r3 = (int) (word >>> 48);
                holderRows[rowBase] = r0;
                holderRows[rowBase + 1] = r1;
                holderRows[rowBase + 2] = r2;
                holderRows[rowBase + 3] = r3;
                if (word != 0L) any = true;
            }
            if (!any) return;
            for (int y = 0; y < 16; y++) {
                int yBase = y << 4;
                for (int z = 0; z < 16; z++) {
                    int rowIdx = yBase | z;
                    int mask;
                    while ((mask = holderRows[rowIdx]) != 0) {
                        int x = Integer.numberOfTrailingZeros(mask);
                        int w = Integer.numberOfTrailingZeros(~(mask >>> x));
                        int run = ((1 << w) - 1) << x;
                        int d = 1;
                        while (z + d < 16 && (holderRows[yBase | (z + d)] & run) == run) d++;
                        int h = 1;
                        outer:
                        while (y + h < 16) {
                            int nyBase = (y + h) << 4;
                            for (int dz = 0; dz < d; dz++) {
                                if ((holderRows[nyBase | (z + dz)] & run) != run) break outer;
                            }
                            h++;
                        }
                        for (int dy = 0; dy < h; dy++) {
                            int cyBase = (y + dy) << 4;
                            for (int dz = 0; dz < d; dz++) {
                                holderRows[cyBase | (z + dz)] &= ~run;
                            }
                        }
                        model((y << 8) | (z << 4) | x, w * .5, h * .5, d * .5, w * .5, h * .5, d * .5);
                    }
                }
            }
        }

        public void block(int local) {
            model(local, .5, .5, .5, .5, .5, .5);
        }

        public void model(int local, double x, double y, double z, double hx, double hy, double hz) {
            add(ox + (local & 15) + x, oy + (local >>> 8) + y, oz + ((local >>> 4) & 15) + z, hx, hy, hz);
        }

        public void segments(double x, double y, double z, DistantMesh mesh, float[] bounds) {
            x -= camX;
            y -= camY;
            z -= camZ;
            if (!visible(x + mesh.minX, y + mesh.minY, z + mesh.minZ,
                    x + mesh.maxX, y + mesh.maxY, z + mesh.maxZ)) return;
            for (int i = 0; i < bounds.length; i += 6) {
                add(x + bounds[i], y + bounds[i + 1], z + bounds[i + 2], bounds[i + 3], bounds[i + 4], bounds[i + 5]);
            }
        }

        public void world(double x, double y, double z, double hx, double hy, double hz) {
            add(x - camX, y - camY, z - camZ, hx, hy, hz);
        }

        private void add(double x, double y, double z, double hx, double hy, double hz) {
            if (!visible(x - hx, y - hy, z - hz, x + hx, y + hy, z + hz)) return;
            int i = count++ * 8;
            boxes.put(i, (float) x);
            boxes.put(i + 1, (float) y);
            boxes.put(i + 2, (float) z);
            boxes.put(i + 4, (float) hx);
            boxes.put(i + 5, (float) hy);
            boxes.put(i + 6, (float) hz);
            if (count == 64) flush();
        }

        private void flush() {
            if (count == 0) return;
            if (!started) {
                glUniform1i(10, 3);
                glUniformMatrix4fv(16, false, projection);
                started = true;
            }
            glUniform4fv(17, boxes.limit(count * 8));
            boxes.clear();
            FullscreenBlit.drawInstances(count);
            count = 0;
        }
    }

    // 只在渲染线程使用；矩阵、数组按需扩容后复用，不缓存跨帧姿态。
    public static final class Prepared {
        public final Matrix4d inverseNativeMvp = new Matrix4d();
        public final Matrix4d pose = new Matrix4d();
        private final Matrix4d modelView = new Matrix4d();
        private final Matrix4f nativeMvp = new Matrix4f();
        private final Vector3d corner = new Vector3d();
        private final Vector4f clip = new Vector4f();
        private final java.util.ArrayList<Box> boxes = new java.util.ArrayList<>();
        private final int[] scissor = new int[4];
        private int count;

        public void begin(Viewport<?> viewport) {
            this.count = 0;
            this.nativeMvp.set(viewport.vanillaProjection).mul(viewport.modelView);
        }

        public boolean isEmpty() { return count == 0; }

        public void add(Viewport<?> viewport, float fadeStart, double hx, double hy, double hz) {
            float minX = Float.POSITIVE_INFINITY, minY = minX;
            float maxX = Float.NEGATIVE_INFINITY, maxY = maxX;
            double farthest = 0;
            boolean crossesCamera = false;
            boolean inFrontOfCamera = false;
            for (int i = 0; i < 8; i++) {
                corner.set((i & 1) == 0 ? -hx : hx, (i & 2) == 0 ? -hy : hy,
                        (i & 4) == 0 ? -hz : hz);
                pose.transformPosition(corner);
                farthest = Math.max(farthest, corner.lengthSquared());
                clip.set((float) corner.x, (float) corner.y, (float) corner.z, 1);
                nativeMvp.transform(clip);
                inFrontOfCamera |= clip.w > 0;
                if (clip.w <= 1e-4f) {
                    crossesCamera = true;
                    continue;
                }
                minX = Math.min(minX, clip.x / clip.w);
                minY = Math.min(minY, clip.y / clip.w);
                maxX = Math.max(maxX, clip.x / clip.w);
                maxY = Math.max(maxY, clip.y / clip.w);
            }
            // 完全位于相机后方的包围盒无需退化为全屏补写。
            if (!inFrontOfCamera || farthest <= (double) fadeStart * fadeStart) return;
            if (crossesCamera) {
                minX = minY = -1;
                maxX = maxY = 1;
            }
            if (minX > 1 || minY > 1 || maxX < -1 || maxY < -1) return;
            minX = Math.max(-1, minX);
            minY = Math.max(-1, minY);
            maxX = Math.min(1, maxX);
            maxY = Math.min(1, maxY);
            int x0 = Math.max(0, (int) Math.floor((minX * 0.5 + 0.5) * viewport.width) - 1);
            int y0 = Math.max(0, (int) Math.floor((minY * 0.5 + 0.5) * viewport.height) - 1);
            int x1 = Math.min(viewport.width, (int) Math.ceil((maxX * 0.5 + 0.5) * viewport.width) + 1);
            int y1 = Math.min(viewport.height, (int) Math.ceil((maxY * 0.5 + 0.5) * viewport.height) + 1);
            if (x1 <= x0 || y1 <= y0) return;
            if (this.count == 0) {
                this.inverseNativeMvp.set(viewport.vanillaProjection)
                        .mul(this.modelView.set(viewport.modelView)).invert();
            }
            if (this.count == this.boxes.size()) this.boxes.add(new Box());
            Box box = this.boxes.get(this.count++);
            // 在 double 中合成逆矩阵，避免远处倾斜表面的重建误差逐级放大。
            pose.invert().mul(this.inverseNativeMvp).get(box.matrix);
            box.hx = (float) hx;
            box.hy = (float) hy;
            box.hz = (float) hz;
            box.x = x0;
            box.y = y0;
            box.width = x1 - x0;
            box.height = y1 - y0;
        }

        public void draw(FullscreenBlit setup, int firstFramebuffer, int secondFramebuffer,
                  boolean scissorEnabled, int[] scissor) {
            try {
                glUniform1i(10, 2);
                glEnable(GL_SCISSOR_TEST);
                for (int i = 0; i < this.count; i++) {
                    Box box = this.boxes.get(i);
                    int x0 = box.x, y0 = box.y;
                    int x1 = x0 + box.width, y1 = y0 + box.height;
                    if (scissorEnabled) {
                        x0 = Math.max(x0, scissor[0]);
                        y0 = Math.max(y0, scissor[1]);
                        x1 = Math.min(x1, scissor[0] + scissor[2]);
                        y1 = Math.min(y1, scissor[1] + scissor[3]);
                    }
                    if (x1 <= x0 || y1 <= y0) continue;
                    glUniformMatrix4fv(11, false, box.matrix);
                    glUniform3f(15, box.hx, box.hy, box.hz);
                    glScissor(x0, y0, x1 - x0, y1 - y0);
                    setup.blit();
                    if (secondFramebuffer >= 0) {
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, secondFramebuffer);
                        setup.blit();
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, firstFramebuffer);
                    }
                }
            } finally {
                glUniform1i(10, 0);
            }
        }
    }

    private static final class Box {
        final float[] matrix = new float[16];
        float hx, hy, hz;
        int x, y, width, height;
    }
}
