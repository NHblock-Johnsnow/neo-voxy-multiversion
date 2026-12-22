package me.cortex.voxy.client.compat.littletiles;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;
import java.util.Arrays;

import static org.lwjgl.opengl.GL15C.GL_DYNAMIC_DRAW;
import static org.lwjgl.opengl.GL15C.glDeleteBuffers;
import static org.lwjgl.opengl.GL30C.glBindBufferBase;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL45C.glCreateBuffers;
import static org.lwjgl.opengl.GL45C.glNamedBufferData;
import static org.lwjgl.opengl.GL45C.glNamedBufferSubData;

/** 仅在渲染线程访问的图集子矩形 SSBO 去重表，每项存储 (u0, v0, du, dv)。 */
final class TiledSpriteTable {
    private static final int INITIAL_CAPACITY = 256;

    private record Key(int u0, int v0, int du, int dv) {}

    private final Object2IntOpenHashMap<Key> index = new Object2IntOpenHashMap<>();
    private float[] data = new float[INITIAL_CAPACITY * 4];
    private int count;
    private int buffer;
    private int gpuCapacity;
    private int uploadedCount;

    TiledSpriteTable() {
        this.index.defaultReturnValue(-1);
    }

    private static int bits(float f) {
        return f == 0.0f ? 0 : Float.floatToIntBits(f);
    }

    int register(float u0, float v0, float du, float dv) {
        Key key = new Key(bits(u0), bits(v0), bits(du), bits(dv));
        int existing = this.index.getInt(key);
        if (existing != -1) return existing;
        int id = this.count++;
        int offset = id * 4;
        if (offset + 4 > this.data.length) {
            this.data = Arrays.copyOf(this.data, this.data.length * 2);
        }
        this.data[offset] = u0;
        this.data[offset + 1] = v0;
        this.data[offset + 2] = du;
        this.data[offset + 3] = dv;
        this.index.put(key, id);
        return id;
    }

    void bind(int slot) {
        if (this.buffer == 0) {
            this.buffer = glCreateBuffers();
        }
        if (this.count > this.gpuCapacity) {
            this.gpuCapacity = Math.max(INITIAL_CAPACITY, Math.max(this.gpuCapacity * 2, this.count));
            glNamedBufferData(this.buffer, (long) this.gpuCapacity * 16L, GL_DYNAMIC_DRAW);
            this.uploadedCount = 0;
        }
        if (this.uploadedCount < this.count) {
            int delta = this.count - this.uploadedCount;
            if (delta <= 256) {
                try (var stack = MemoryStack.stackPush()) {
                    upload(stack.mallocFloat(delta * 4));
                }
            } else {
                FloatBuffer buf = MemoryUtil.memAllocFloat(delta * 4);
                try {
                    upload(buf);
                } finally {
                    MemoryUtil.memFree(buf);
                }
            }
            this.uploadedCount = this.count;
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, slot, this.buffer);
    }

    private void upload(FloatBuffer buf) {
        buf.put(data, uploadedCount * 4, buf.capacity()).flip();
        glNamedBufferSubData(buffer, (long) uploadedCount * 16L, buf);
    }

    void reset() {
        this.index.clear();
        this.count = 0;
        this.uploadedCount = 0;
    }

    void free() {
        reset();
        if (this.buffer != 0) {
            glDeleteBuffers(this.buffer);
            this.buffer = 0;
            this.gpuCapacity = 0;
        }
    }
}
