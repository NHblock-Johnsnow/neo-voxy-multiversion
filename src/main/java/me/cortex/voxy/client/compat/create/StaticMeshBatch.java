package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.Viewport;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.lwjgl.opengl.GL45C.*;

/** 仅合并连续、同渲染状态的不透明静态网格。 */
public final class StaticMeshBatch {
    // 轻量批次不上传包围盒，避免计算调度开销超过省下的顶点处理。
    private static final int COMMAND_BYTES = 32, CULL_BYTES = 64;
    private static final int MIN_BATCH = 64, MIN_HIZ_MESHES = 96;
    private static final int MIN_HIZ_QUADS = 32768, MIN_AVERAGE_QUADS = 128;
    private final DistantMesh[] pending = new DistantMesh[512];
    private final Matrix4f transform = new Matrix4f();
    private int size, buffer, indices;
    private ByteBuffer commands;
    private Shader cull;
    private boolean freshDepth, cullUnavailable;
    private int batches, indirect, tested, runs, direct, dispatches;

    public void beginFrame() {
        freshDepth = false;
        batches = indirect = tested = direct = dispatches = 0;
    }

    public void depthBuilt() {
        freshDepth = true;
    }

    public void submit(AbstractRenderPipeline pipeline, Viewport<?> view, DistantMesh mesh, boolean curved) {
        if (curved || mesh.page == null) {
            flush(pipeline, view);
            mesh.drawPrepared(view, transform, curved);
            return;
        }
        if (size == pending.length) flush(pipeline, view);
        if (size == 0 || pending[size - 1].page != mesh.page) runs++;
        pending[size++] = mesh;
        indices += mesh.preparedIndices();
    }

    public void flush(AbstractRenderPipeline pipeline, Viewport<?> view) {
        if (size == 0) return;
        try {
            if (size < MIN_BATCH || runs * 8 > size || (size < MIN_HIZ_MESHES && indices > size * 256 * 6)) {
                direct += size;
                for (int i = 0; i < size; i++) pending[i].drawPrepared(view, transform, false);
                return;
            }
            drawIndirect(pipeline, view);
        } finally {
            discard();
        }
    }

    public void discard() {
        Arrays.fill(pending, 0, size, null);
        size = indices = runs = 0;
    }

    private void drawIndirect(AbstractRenderPipeline pipeline, Viewport<?> view) {
        if (buffer == 0) {
            buffer = glCreateBuffers();
            commands = MemoryUtil.memAlloc(pending.length * CULL_BYTES);
        }
        // 仅使用当前帧、同投影的深度金字塔。
        boolean useDepth = freshDepth && !cullUnavailable && size >= MIN_HIZ_MESHES && !pipeline.hasTAA()
                && indices >= 6 * Math.max(MIN_HIZ_QUADS, size * MIN_AVERAGE_QUADS);
        int stride = useDepth ? CULL_BYTES : COMMAND_BYTES;
        commands.clear();
        for (int i = 0; i < size; i++) pending[i].writeCommand(commands, i, view, useDepth);
        commands.flip();
        glNamedBufferData(buffer, commands, GL_STREAM_DRAW);
        if (useDepth) testDepth(pipeline, view);

        int previous = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, buffer);
        try {
            DistantShaders.uploadTransform(view.MVP);
            glUniform3f(6, 0, 0, -1);
            // 保持原顺序，跨页共享一次命令上传和深度测试。
            for (int first = 0; first < size;) {
                var page = pending[first].page;
                int end = first + 1;
                while (end < size && pending[end].page == page) end++;
                int vao = page.vao;
                glVertexArrayVertexBuffer(vao, 1, buffer, 20, stride);
                glEnableVertexArrayAttrib(vao, 7);
                try {
                    glBindVertexArray(vao);
                    glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_INT, (long) first * stride, end - first, stride);
                } finally {
                    glDisableVertexArrayAttrib(vao, 7);
                    glVertexArrayVertexBuffer(vao, 1, 0, 0, stride);
                }
                first = end;
                batches++;
            }
        } finally {
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, previous);
        }
        indirect += size;
    }

    private void testDepth(AbstractRenderPipeline pipeline, Viewport<?> view) {
        if (cull == null) {
            try {
                cull = Shader.make().apply(pipeline.properties::apply)
                        .add(ShaderType.COMPUTE, "voxy:compat/static_cull.comp").compile().name("static_mesh_cull");
            } catch (RuntimeException error) {
                cullUnavailable = true;
                me.cortex.voxy.common.Logger.error("Static mesh Hi-Z unavailable, keeping indirect draws", error);
                return;
            }
        }
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        int texture = glGetIntegeri(GL_TEXTURE_BINDING_2D, 3);
        int sampler = glGetIntegeri(GL_SAMPLER_BINDING, 3);
        int generic = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int previous = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        long start = previous == 0 ? 0 : glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, 0);
        long length = previous == 0 ? 0 : glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, 0);
        try {
            cull.bind();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, buffer);
            glBindTextureUnit(3, view.hiZBuffer.getHizTextureId());
            glBindSampler(3, 0);
            DistantShaders.uploadTransform(view.MVP);
            glDispatchCompute((size + 63) / 64, 1, 1);
            glMemoryBarrier(GL_COMMAND_BARRIER_BIT | GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT);
        } finally {
            if (previous != 0 && length > 0) glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, previous, start, length);
            else glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, previous);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, generic);
            glBindTextureUnit(3, texture);
            glBindSampler(3, sampler);
            glUseProgram(program);
        }
        dispatches++;
        tested += size;
    }

    public String debug() {
        return "Static candidates/cache/culled " + DistantMesh.candidates + "/" + DistantMesh.cacheHits + "/" + DistantMesh.rejected
                + " direct/MDI/runs " + direct + "/" + indirect + "/" + batches
                + " Hi-Z tested/passes " + tested + "/" + dispatches;
    }

    public String memoryDebug() {
        return "Distant mesh MiB " + (DistantMesh.residentBytes() >> 20)
                + " page KiB used/total " + (StaticMeshPage.used >> 10) + "/" + (StaticMeshPage.allocated >> 10);
    }

    public void free() {
        if (buffer != 0) {
            glDeleteBuffers(buffer);
            MemoryUtil.memFree(commands);
        }
        if (cull != null) cull.free();
    }
}
