package me.cortex.voxy.client.core.model.bakery;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

public class SoftwareRasterizer {
    private final Vector4f scratch = new Vector4f();

    private final Vector3f scratch1 = new Vector3f();
    private final Vector3f scratch2 = new Vector3f();
    private final Vector3f scratch3 = new Vector3f();
    private final Vector3f scratch4 = new Vector3f();
    private final Vector3f qmuv1 = new Vector3f();
    private final Vector3f qmuv2 = new Vector3f();
    private final Vector3f qmuv3 = new Vector3f();
    private final Vector3f qmuv4 = new Vector3f();


    private final Vector3f scratchR1 = new Vector3f();
    private final Vector3f scratchR2 = new Vector3f();
    private final Vector3f scratchR3 = new Vector3f();
    private final Vector3f a1 = new Vector3f();
    private final Vector3f a2 = new Vector3f();
    private final Vector3f a3 = new Vector3f();
    private int quadColour;
    private boolean uniformColour;

    private static final long DEPTH_MASK = ((1L<<24)-1)<<(64-24);
    private static final long CLEAR_VALUE = DEPTH_MASK;

    private final int targetSize;
    private final long[] framebuffer;

    private boolean cullBackFace;
    private boolean doTheBlending;
    private boolean replaceTranslucentColour;

    private int samplerWidth;
    private int samplerHeight;
    private int[] samplerTexture;

    public SoftwareRasterizer(int targetSize) {
        this.targetSize = targetSize;
        this.framebuffer = new long[targetSize*targetSize];
    }

    public void setFaceCull(boolean isBackFaceCulling) {
        this.cullBackFace = isBackFaceCulling;
    }

    public void setBlending(boolean blending) {
        this.setBlending(blending, false);
    }

    public void setBlending(boolean blending, boolean replaceTranslucentColour) {
        this.doTheBlending = blending;
        this.replaceTranslucentColour = replaceTranslucentColour;
    }

    public void setSamplerTexture(int[] texture, int width, int height) {
        if (texture.length != width * height) {
            throw new IllegalArgumentException("Texture dimensions do not match pixel count");
        }
        this.samplerTexture = texture;
        this.samplerWidth = width;
        this.samplerHeight = height;
    }

    private int sampleTexture(float u, float v) {
        int pu = Math.clamp(Math.round(u*this.samplerWidth-0.5f), 0, this.samplerWidth-1);
        int pv = Math.clamp(Math.round(v*this.samplerHeight-0.5f), 0, this.samplerHeight-1);
        return this.samplerTexture[this.samplerWidth*pv+pu];
    }

    public void clear() {
        Arrays.fill(this.framebuffer, CLEAR_VALUE);
    }

    public void raster(Matrix4f mvp, ReuseVertexConsumer vertices) {
        this.raster(mvp, vertices.getAddress(), vertices.quadCount());
    }
    public void raster(Matrix4f mvp, long verticesAddr, int quadCount) {
        if (quadCount == 0) return;
        for (int i = 0; i < quadCount; i++) {
            this.rasterQuad(mvp, verticesAddr+ReuseVertexConsumer.VERTEX_FORMAT_SIZE*4L*i);
        }
    }

    private void rasterQuad(Matrix4f transform, long addr) {
        loadTransformPos(transform, addr, 0, this.scratch1, this.qmuv1);
        loadTransformPos(transform, addr, 1, this.scratch2, this.qmuv2);
        loadTransformPos(transform, addr, 2, this.scratch3, this.qmuv3);
        loadTransformPos(transform, addr, 3, this.scratch4, this.qmuv4);
        int c0 = MemoryUtil.memGetInt(addr + 24);
        int c1 = MemoryUtil.memGetInt(addr + ReuseVertexConsumer.VERTEX_FORMAT_SIZE + 24);
        int c2 = MemoryUtil.memGetInt(addr + ReuseVertexConsumer.VERTEX_FORMAT_SIZE * 2L + 24);
        int c3 = MemoryUtil.memGetInt(addr + ReuseVertexConsumer.VERTEX_FORMAT_SIZE * 3L + 24);
        this.quadColour = c0;
        this.uniformColour = ((c0 ^ c1) | (c0 ^ c2) | (c0 ^ c3)) == 0;


        // Split the quad into triangles 0-1-2 and 2-3-0.
        this.scratchR1.set(this.scratch1);
        this.scratchR2.set(this.scratch2);
        this.scratchR3.set(this.scratch3);
        this.a1.set(this.qmuv1);
        this.a2.set(this.qmuv2);
        this.a3.set(this.qmuv3);
        this.rasterTriangle(false, c0, c1, c2);
        this.scratchR1.set(this.scratch3);
        this.scratchR2.set(this.scratch4);
        this.scratchR3.set(this.scratch1);
        this.a1.set(this.qmuv3);
        this.a2.set(this.qmuv4);
        this.a3.set(this.qmuv1);
        this.rasterTriangle(true, c2, c3, c0);
    }

    private void rasterTriangle(boolean orZero, int c1, int c2, int c3) {
        Vector3f v1 = this.scratchR1;
        Vector3f v2 = this.scratchR2;
        Vector3f v3 = this.scratchR3;


        float area = edge(v1, v2, v3);

        // Cutout cards and explicitly marked complex models are two-sided during offline baking.
        int meta = Float.floatToRawIntBits(this.a1.x);
        if ((meta & (ReuseVertexConsumer.META_ALPHA_DISCARD | ReuseVertexConsumer.META_NO_FACE_CULL)) == 0
                && (area < 0) == this.cullBackFace) {
            return;
        }

        if (Math.abs(area)<0.001) {
            return;//Degenerate triangle
        }

        int minX = Math.max((int) Math.floor(Math.min(Math.min(v1.x, v2.x), v3.x)), 0);
        int maxX = Math.min((int) Math.ceil(Math.max(Math.max(v1.x, v2.x), v3.x)), this.targetSize-1);
        int minY = Math.max((int) Math.floor(Math.min(Math.min(v1.y, v2.y), v3.y)), 0);
        int maxY = Math.min((int) Math.ceil(Math.max(Math.max(v1.y, v2.y), v3.y)), this.targetSize-1);

        float invArea = 1.0f/area;
        for (int py = minY; py<=maxY; py++) {
            for (int px = minX; px<=maxX; px++) {
                float cx = px+0.5f;
                float cy = py+0.5f;
                float w1 = edge(v2, v3, cx, cy)*invArea;
                float w2 = edge(v3, v1, cx, cy)*invArea;
                float w3 = 1.0f-w1-w2;
                if (w1>=0.0f&&w2>=0.0f&&w3>=0.0f) {
                    this.rasterPixel(px+py*this.targetSize, w1, w2, w3, c1, c2, c3);
                }
            }
        }
    }

    private void rasterPixel(int index, float b1, float b2, float b3, int c1, int c2, int c3) {
        float z = Math.fma(b1, this.scratchR1.z, Math.fma(b2, this.scratchR2.z, b3 * this.scratchR3.z));
        z = Math.fma(z,0.5f,0.5f);
        if (z < 0.0f && -0.000001f <= z) {
            z = 0;
        }
        if (z < 0.0f || z > 1.0f) {
            return;
        }


        int meta = Float.floatToRawIntBits(this.a1.x);
        float u = Math.fma(b1, this.a1.y, Math.fma(b2, this.a2.y, b3 * this.a3.y));
        float v = Math.fma(b1, this.a1.z, Math.fma(b2, this.a2.z, b3 * this.a3.z));

        int colour = this.sampleTexture(u, v);
        int vertexColour = this.uniformColour ? this.quadColour : interpolateAbgr(c1, c2, c3, b1, b2, b3);
        if (vertexColour != 0xFFFFFFFF) {
            colour = multiplyAbgr(colour, vertexColour);
        }


        final int ALPHA_CUTOFF_THRESHOLD = 0;
        if ((meta & ReuseVertexConsumer.META_ALPHA_DISCARD) != 0
                && (colour >>> 24) <= ALPHA_CUTOFF_THRESHOLD) {
            return;
        }

        this.framebuffer[index] += (1L<<32);

        long depthVal = ((long) (((double)z)*((1<<24)-1)))<<(64-24);
        if (depthVal == DEPTH_MASK) {
            depthVal--;
        }
        if (Long.compareUnsigned(this.framebuffer[index],depthVal)<=0) {
            return;
        }
        this.framebuffer[index] &= ~DEPTH_MASK;
        this.framebuffer[index] |= depthVal;

        this.framebuffer[index] &= ~(1L<<39);
        this.framebuffer[index] |= ((long)(meta&4))<<37;

        int srcColour = (int) this.framebuffer[index];
        this.framebuffer[index] &= ~Integer.toUnsignedLong(-1);

        if (this.doTheBlending && !this.replaceTranslucentColour) {
            colour = doBlending(srcColour, colour);
        }


        this.framebuffer[index] |= Integer.toUnsignedLong(colour);
    }


    private static int doBlending(int back, int front) {
        int a = front >>> 24;
        if (a == 0) return back;
        if (a == 255 || (back >>> 24) == 0) return front;

        // 直通 Alpha，背景只贡献前景透过的部分。
        int fg = a * 255;
        int bg = (back >>> 24) * (255 - a);
        int total = fg + bg;
        int result = ((total + 127) / 255) << 24;
        for (int shift = 0; shift < 24; shift += 8) {
            int sum = ((front >>> shift) & 255) * fg + ((back >>> shift) & 255) * bg;
            result |= ((sum + total / 2) / total) << shift;
        }
        return result;
    }

    // 使用与 UV 一致的重心权重；同色 quad 走常量快路径。
    private static int interpolateAbgr(int c1, int c2, int c3, float b1, float b2, float b3) {
        int packed = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            float channel = Math.fma(b1, (c1 >>> shift) & 255,
                    Math.fma(b2, (c2 >>> shift) & 255, b3 * ((c3 >>> shift) & 255)));
            packed |= Math.max(0, Math.min(255, Math.round(channel))) << shift;
        }
        return packed;
    }

    private static int multiplyAbgr(int base, int tint) {
        int a = (((base >>> 24) & 0xFF) * ((tint >>> 24) & 0xFF)) / 255;
        int b = (((base >>> 16) & 0xFF) * ((tint >>> 16) & 0xFF)) / 255;
        int g = (((base >>> 8) & 0xFF) * ((tint >>> 8) & 0xFF)) / 255;
        int r = ((base & 0xFF) * (tint & 0xFF)) / 255;
        return (a << 24) | (b << 16) | (g << 8) | r;
    }

    private static float edge(Vector3f a, Vector3f b, Vector3f c) {
        return (c.x-a.x)*(b.y-a.y) - (c.y-a.y) * (b.x-a.x);
    }

    private static float edge(Vector3f a, Vector3f b, float cx, float cy) {
        return (cx-a.x)*(b.y-a.y) - (cy-a.y) * (b.x-a.x);
    }


    private void loadTransformPos(Matrix4f transform, long addr, int vert, Vector3f out, Vector3f otherAttributesOut) {
        this.scratch.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE);
        otherAttributesOut.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE+3*4);
        this.scratch.w = 1.0f;
        var vec = transform.transformProject(this.scratch);
        if (Math.abs(this.scratch.w-1.0f)>0.000001f)
            throw new IllegalStateException();
        out.set(
                Math.fma(vec.x, 0.5f, 0.5f) * this.targetSize,
                Math.fma(vec.y, 0.5f, 0.5f) * this.targetSize,
                vec.z
        );
    }

    public long[] getRawFramebuffer() {
        return this.framebuffer;
    }
}
