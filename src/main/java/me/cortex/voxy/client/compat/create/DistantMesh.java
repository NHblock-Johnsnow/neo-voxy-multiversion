package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.NativeLodSelection;
import org.joml.Matrix4fc;
import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL11C.GL_FLOAT;
import static org.lwjgl.opengl.GL11C.GL_TRIANGLES;
import static org.lwjgl.opengl.GL11C.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL11C.GL_UNSIGNED_INT;
import static org.lwjgl.opengl.GL11C.glDrawElements;
import static org.lwjgl.opengl.GL15C.GL_STATIC_DRAW;
import static org.lwjgl.opengl.GL15C.glDeleteBuffers;
import static org.lwjgl.opengl.GL20C.glUniform3f;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL30C.glDeleteVertexArrays;
import static org.lwjgl.opengl.GL45C.glCreateBuffers;
import static org.lwjgl.opengl.GL45C.glCreateVertexArrays;
import static org.lwjgl.opengl.GL45C.glEnableVertexArrayAttrib;
import static org.lwjgl.opengl.GL45C.glNamedBufferData;
import static org.lwjgl.opengl.GL45C.glNamedBufferSubData;
import static org.lwjgl.opengl.GL45C.glVertexArrayAttribBinding;
import static org.lwjgl.opengl.GL45C.glVertexArrayAttribFormat;
import static org.lwjgl.opengl.GL45C.glVertexArrayAttribIFormat;
import static org.lwjgl.opengl.GL45C.glVertexArrayElementBuffer;
import static org.lwjgl.opengl.GL45C.glVertexArrayVertexBuffer;

public final class DistantMesh {
    public static final int STRIDE = 32;

    private static int sharedIndexBuffer;
    private static int sharedIndexQuadCapacity;

    final StaticMeshPage page;
    private final int baseVertex;
    private final int vao;
    private final int vbo;
    private final int quadCount;
    private final int lodBuffer;
    private final int coarseVbo;
    private final float[] grids;
    private final int[] lodCounts;
    private final long[] lodOffsets;
    private final long lodBytes;
    private int boundElementBuffer;
    private int boundLevel;
    private int lastDrawLevel;
    private float lastDrawBlend;
    private NativeLodSelection cachedSelection;
    private int cachedRevision, cachedLevel;
    private double cachedX, cachedY, cachedZ;

    public static long submittedTriangles, fullDetailTriangles;
    public static int coarseDraws, detailedDraws;
    static int candidates, cacheHits, rejected;
    public static int rotorInstances, rotorCalls;
    private static long standaloneBytes;

    public static long residentBytes() {
        return standaloneBytes + StaticMeshPage.allocated + sharedIndexQuadCapacity * 24L;
    }

    // 只缩短预取网格的保留带，始终覆盖候选区。
    public static boolean memoryPressure() {
        return residentBytes() >= (256L << 20);
    }

    public static void beginFrame() {
        submittedTriangles = fullDetailTriangles = 0;
        rotorInstances = rotorCalls = 0;
        coarseDraws = detailedDraws = candidates = cacheHits = rejected = 0;
    }

    public int lastDrawLevel() { return this.lastDrawLevel; }
    public float lastDrawBlend() { return this.lastDrawBlend; }

    public int quadCount() {
        return this.quadCount;
    }

    //Vertex bytes held on the GPU. The shared index buffer is not counted - it is one allocation for
    //every mesh in the game, so charging it per mesh would say the wrong thing about what a mesh costs.
    public long gpuByteSize() {
        return (long) this.quadCount * 4L * STRIDE + this.lodBytes;
    }

    //Mesh-local extent, so a draw can frustum-test without the caller having to know what went in
    public float minX, minY, minZ, maxX, maxY, maxZ;

    DistantMesh(ByteBuffer vertexData, int quadCount, DistantMeshLod lod, boolean shared) {
        this.quadCount = quadCount;
        this.grids = lod.grids;
        this.lodBytes = lod.byteSize();
        this.lodCounts = new int[lod.grids.length];
        this.lodOffsets = new long[lod.grids.length];
        ensureIndexCapacity(quadCount);
        // 自定义索引层仍使用独立缓冲，避免复制和重排索引。
        boolean indexed = lodBytes != 0 && lod.vertices == null;
        page = shared && !indexed ? StaticMeshPage.allocate(quadCount * 4 + (int) (lodBytes / STRIDE)) : null;
        baseVertex = page == null ? 0 : page.offset;
        vbo = page == null ? glCreateBuffers() : page.buffer;
        if (page == null) glNamedBufferData(vbo, vertexData, GL_STATIC_DRAW);
        else glNamedBufferSubData(vbo, (long) baseVertex * STRIDE, vertexData);
        vao = page == null ? createVao(vbo) : page.vao;
        boundElementBuffer = sharedIndexBuffer;
        lodBuffer = indexed ? glCreateBuffers() : 0;
        coarseVbo = page == null && lod.vertices != null && lodBytes != 0 ? glCreateBuffers() : 0;
        if (page == null) standaloneBytes += gpuByteSize();
        if (lodBytes == 0) return;
        int buffer = page != null ? vbo : indexed ? lodBuffer : coarseVbo;
        long offset = page == null ? 0 : (long) (baseVertex + quadCount * 4) * STRIDE;
        if (page == null) glNamedBufferData(buffer, lodBytes, GL_STATIC_DRAW);
        for (int i = 0; i < lod.grids.length; i++) {
            int[] data = indexed ? lod.indices[i] : lod.vertices[i];
            lodCounts[i] = lod.indexCount(i);
            lodOffsets[i] = offset;
            glNamedBufferSubData(buffer, offset, data);
            offset += data.length * 4L;
        }
    }

    static int createVao(int buffer) {
        int vao = glCreateVertexArrays();
        glVertexArrayVertexBuffer(vao, 0, buffer, 0, STRIDE);
        glVertexArrayElementBuffer(vao, sharedIndexBuffer);
        glEnableVertexArrayAttrib(vao, 0);
        glVertexArrayAttribFormat(vao, 0, 3, GL_FLOAT, false, 0);
        glVertexArrayAttribBinding(vao, 0, 0);

        glEnableVertexArrayAttrib(vao, 1);
        glVertexArrayAttribFormat(vao, 1, 2, GL_FLOAT, false, 12);
        glVertexArrayAttribBinding(vao, 1, 0);

        glEnableVertexArrayAttrib(vao, 2);
        glVertexArrayAttribFormat(vao, 2, 2, GL_UNSIGNED_BYTE, true, 20);
        glVertexArrayAttribBinding(vao, 2, 0);

        glEnableVertexArrayAttrib(vao, 3);
        glVertexArrayAttribFormat(vao, 3, 1, GL_UNSIGNED_BYTE, true, 22);
        glVertexArrayAttribBinding(vao, 3, 0);

        glEnableVertexArrayAttrib(vao, 4);
        glVertexArrayAttribIFormat(vao, 4, 1, GL_UNSIGNED_BYTE, 23);
        glVertexArrayAttribBinding(vao, 4, 0);

        glEnableVertexArrayAttrib(vao, 5);
        glVertexArrayAttribFormat(vao, 5, 4, GL_UNSIGNED_BYTE, true, 24);
        glVertexArrayAttribBinding(vao, 5, 0);

        glEnableVertexArrayAttrib(vao, 6);
        glVertexArrayAttribIFormat(vao, 6, 1, GL_UNSIGNED_INT, 28);
        glVertexArrayAttribBinding(vao, 6, 0);
        return vao;
    }

    //Grows the shared quad->triangles index buffer (0,1,2, 2,3,0 per quad)
    private static void ensureIndexCapacity(int quads) {
        if (quads <= sharedIndexQuadCapacity) {
            return;
        }
        int capacity = Math.max(quads, Math.max(sharedIndexQuadCapacity * 2, 4096));
        int[] indices = new int[capacity * 6];
        for (int q = 0; q < capacity; q++) {
            int base = q * 4, i = q * 6;
            indices[i] = base;
            indices[i + 1] = base + 1;
            indices[i + 2] = base + 2;
            indices[i + 3] = base + 2;
            indices[i + 4] = base + 3;
            indices[i + 5] = base;
        }
        // 保持对象名，已有 VAO 自动看到扩容后的缓冲，避免滞留多份旧索引。
        if (sharedIndexBuffer == 0) sharedIndexBuffer = glCreateBuffers();
        glNamedBufferData(sharedIndexBuffer, indices, GL_STATIC_DRAW);
        sharedIndexQuadCapacity = capacity;
    }

    //Caller is responsible for program, uniforms, textures and depth state
    public void draw() {
        this.draw(0, 0);
    }

    // 静态网格仅在视图、位置和投影参数完全一致时复用结果。
    public boolean prepareAt(Viewport<?> viewport, double x, double y, double z) {
        candidates++;
        var selection = viewport.lodSelection;
        boolean flat = me.cortex.voxy.client.config.VoxyConfig.CONFIG.earthCurveRatio < 50;
        if (flat && cachedSelection == selection && cachedRevision == selection.revision()
                && cachedX == x && cachedY == y && cachedZ == z) {
            cacheHits++;
            if (cachedLevel < 0) rejected++;
            return cachedLevel >= 0;
        }
        cachedSelection = flat ? selection : null;
        cachedRevision = selection.revision();
        cachedX = x;
        cachedY = y;
        cachedZ = z;
        float dx = (float) (x - viewport.cameraX);
        float dy = (float) (y - viewport.cameraY);
        float dz = (float) (z - viewport.cameraZ);
        if (!DistantVisibility.testBox(viewport, dx + minX, dy + minY, dz + minZ,
                dx + maxX, dy + maxY, dz + maxZ)) {
            rejected++;
            cachedLevel = -1;
            return false;
        }
        cachedLevel = levelAt(selection, x, y, z);
        return true;
    }

    private int levelAt(NativeLodSelection selection, double x, double y, double z) {
        if (grids.length == 0) return 0;
        int level = selection.level(x + minX, y + minY, z + minZ, x + maxX, y + maxY, z + maxZ);
        return selectLevel(level == 0 ? 0 : 1 << level);
    }

    private int vertexOffset() {
        return cachedLevel == 0 ? baseVertex : (int) (lodOffsets[cachedLevel - 1] / STRIDE);
    }

    int preparedIndices() {
        return cachedLevel == 0 ? quadCount * 6 : lodCounts[cachedLevel - 1];
    }

    private int recordDraw(int level) {
        int count = level == 0 ? quadCount * 6 : lodCounts[level - 1];
        fullDetailTriangles += quadCount * 2L;
        submittedTriangles += count / 3;
        if (level == 0) detailedDraws++; else coarseDraws++;
        return count;
    }

    void writeCommand(ByteBuffer out, int index, Viewport<?> view, boolean useDepth) {
        float x = (float) (cachedX - view.cameraX);
        float y = (float) (cachedY - view.cameraY);
        float z = (float) (cachedZ - view.cameraZ);
        out.putInt(recordDraw(cachedLevel)).putInt(1).putInt(0).putInt(vertexOffset()).putInt(index);
        out.putFloat(x).putFloat(y).putFloat(z);
        if (!useDepth) return;
        out.putFloat(minX + x).putFloat(minY + y).putFloat(minZ + z).putInt(0);
        out.putFloat(maxX + x).putFloat(maxY + y).putFloat(maxZ + z).putInt(0);
    }

    void drawPrepared(Viewport<?> view, org.joml.Matrix4f transform, boolean curved) {
        DistantShaders.uploadTranslation(transform, view.MVP, (float) (cachedX - view.cameraX),
                (float) (cachedY - view.cameraY), (float) (cachedZ - view.cameraZ), curved);
        if (page == null) {
            draw(cachedLevel, 0);
            return;
        }
        glUniform3f(6, 0, 0, 0);
        glBindVertexArray(vao);
        org.lwjgl.opengl.GL32C.glDrawElementsBaseVertex(GL_TRIANGLES, recordDraw(cachedLevel),
                GL_UNSIGNED_INT, 0L, vertexOffset());
    }

    // 动态模型每次按当前姿态计算一次包围盒，剔除和层级选择共用。
    int modelLevel(Viewport<?> view, Matrix4fc m, double worldX, double worldY, double worldZ) {
        double x = ((double) minX + maxX) * .5, y = ((double) minY + maxY) * .5, z = ((double) minZ + maxZ) * .5;
        double hx = ((double) maxX - minX) * .5, hy = ((double) maxY - minY) * .5, hz = ((double) maxZ - minZ) * .5;
        double cx = m.m00() * x + m.m10() * y + m.m20() * z + m.m30() + worldX;
        double cy = m.m01() * x + m.m11() * y + m.m21() * z + m.m31() + worldY;
        double cz = m.m02() * x + m.m12() * y + m.m22() * z + m.m32() + worldZ;
        double ex = Math.abs(m.m00()) * hx + Math.abs(m.m10()) * hy + Math.abs(m.m20()) * hz;
        double ey = Math.abs(m.m01()) * hx + Math.abs(m.m11()) * hy + Math.abs(m.m21()) * hz;
        double ez = Math.abs(m.m02()) * hx + Math.abs(m.m12()) * hy + Math.abs(m.m22()) * hz;
        double dx = cx - view.cameraX, dy = cy - view.cameraY, dz = cz - view.cameraZ;
        if (!DistantVisibility.testBox(view,
                Math.nextDown((float) (dx - ex)), Math.nextDown((float) (dy - ey)), Math.nextDown((float) (dz - ez)),
                Math.nextUp((float) (dx + ex)), Math.nextUp((float) (dy + ey)), Math.nextUp((float) (dz + ez)))) return -1;
        if (grids.length == 0) return 0;
        int level = view.lodSelection.level(cx - ex, cy - ey, cz - ez, cx + ex, cy + ey, cz + ez);
        if (level == 0) return 0;
        double scale = Math.max(Math.abs(m.m00()) + Math.abs(m.m10()) + Math.abs(m.m20()),
                Math.max(Math.abs(m.m01()) + Math.abs(m.m11()) + Math.abs(m.m21()),
                        Math.abs(m.m02()) + Math.abs(m.m12()) + Math.abs(m.m22())));
        return scale > 0 ? selectLevel((float) ((1 << level) / scale)) : 0;
    }

    private int selectLevel(float grid) {
        int level = 0;
        // 原生零级保留专属模型细节；缺少对应粗级时选更细的已有网格。
        while (level < this.grids.length && grid >= this.grids[level]) level++;
        return level;
    }

    public void drawTranslucent(Viewport<?> viewport, Matrix4fc transform) {
        this.drawTranslucent(viewport.lodSelection, transform, viewport.width, viewport.height);
    }

    void drawTranslucent(NativeLodSelection selection, Matrix4fc transform, int width, int height) {
        // 半透明层保留原有面数与顺序，只跳过整体小于一个像素的网格。
        if (!this.skipSubpixel(selection, transform, width, height)) this.draw();
    }

    public void drawThin(Viewport<?> viewport, Matrix4fc transform, double x, double y, double z) {
        if (!skipSubpixel(viewport.lodSelection, transform, viewport.width, viewport.height)) draw(levelAt(viewport.lodSelection, x, y, z), 0);
    }

    /** 仅合并同一叶轮网格和层级，矩阵沿用单次绘制的投影结果。 */
    public static final class RotorBatch {
        private static final int LIMIT = 32;
        private final java.nio.FloatBuffer matrices = org.lwjgl.BufferUtils.createFloatBuffer(LIMIT * 16);
        private DistantMesh mesh;
        private int level, count;

        public void submit(DistantMesh rotor, Viewport<?> view, Matrix4fc transform, double x, double y, double z) {
            if (rotor.skipSubpixel(view.lodSelection, transform, view.width, view.height)) return;
            int selected = rotor.levelAt(view.lodSelection, x, y, z);
            if (mesh != rotor || level != selected || count == LIMIT) flush();
            mesh = rotor;
            level = selected;
            transform.get(count++ * 16, matrices);
        }

        public void flush() {
            if (count == 0) return;
            rotorInstances += count;
            rotorCalls++;
            matrices.limit(count * 16);
            if (count == 1) {
                org.lwjgl.opengl.GL20C.glUniformMatrix4fv(0, false, matrices);
                mesh.draw(level, 0);
            } else {
                org.lwjgl.opengl.GL20C.glUniformMatrix4fv(24, false, matrices);
                mesh.draw(level, 0, count);
            }
            reset();
        }

        public void reset() {
            matrices.clear();
            mesh = null;
            count = 0;
        }
    }

    private boolean skipSubpixel(NativeLodSelection selection, Matrix4fc transform, int width, int height) {
        if (DistantMeshLod.isSubpixel(transform, this.minX, this.minY, this.minZ,
                this.maxX, this.maxY, this.maxZ, width, height,
                selection.visibilityPixels, selection.fullDetailDistance)) {
            fullDetailTriangles += this.quadCount * 2L;
            return true;
        }
        return false;
    }

    /** 深度回放必须复用颜色阶段的级别和变形进度。 */
    public void draw(int level, float blend) {
        draw(level, blend, 1);
    }

    private void draw(int level, float blend, int instances) {
        if (this.coarseVbo != 0) blend = 0;
        this.lastDrawLevel = level;
        this.lastDrawBlend = blend;
        float grid = level == 0 ? 0 : this.grids[level - 1];
        float next = level < this.grids.length ? this.grids[level] : grid;
        // 粗外壳已在烘焙时成形，颜色与深度回写必须绑定同一份顶点。
        glUniform3f(6, this.coarseVbo == 0 ? grid : 0, this.coarseVbo == 0 ? next : 0, instances > 1 ? -2 : blend);
        if (this.coarseVbo != 0 && this.boundLevel != level) {
            glVertexArrayVertexBuffer(this.vao, 0, level == 0 ? this.vbo : this.coarseVbo,
                    level == 0 ? 0 : this.lodOffsets[level - 1], STRIDE);
            this.boundLevel = level;
        }
        int elementBuffer = level == 0 || this.coarseVbo != 0 ? sharedIndexBuffer : this.lodBuffer;
        if (this.boundElementBuffer != elementBuffer) {
            glVertexArrayElementBuffer(this.vao, elementBuffer);
            this.boundElementBuffer = elementBuffer;
        }
        int count = recordDraw(level);
        glBindVertexArray(this.vao);
        long offset = level == 0 || this.coarseVbo != 0 ? 0 : this.lodOffsets[level - 1];
        if (instances == 1) {
            glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_INT, offset);
            return;
        }
        int extra = instances - 1;
        submittedTriangles += (long) extra * (count / 3);
        fullDetailTriangles += (long) extra * quadCount * 2;
        if (level == 0) detailedDraws += extra; else coarseDraws += extra;
        org.lwjgl.opengl.GL31C.glDrawElementsInstanced(GL_TRIANGLES, count, GL_UNSIGNED_INT, offset, instances);
    }

    public void free() {
        if (page != null) {
            page.release(baseVertex);
            return;
        }
        standaloneBytes -= gpuByteSize();
        glDeleteVertexArrays(this.vao);
        glDeleteBuffers(this.vbo);
        if (this.lodBuffer != 0) glDeleteBuffers(this.lodBuffer);
        if (this.coarseVbo != 0) glDeleteBuffers(this.coarseVbo);
    }
}
