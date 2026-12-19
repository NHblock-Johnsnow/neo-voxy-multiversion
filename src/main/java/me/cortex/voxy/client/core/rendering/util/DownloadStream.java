package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.function.Consumer;

import static me.cortex.voxy.common.util.AllocationArena.SIZE_LIMIT;
import static org.lwjgl.opengl.GL30C.GL_MAP_READ_BIT;
import static org.lwjgl.opengl.GL42.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT;
import static org.lwjgl.opengl.GL45.glCopyNamedBufferSubData;

public class DownloadStream {
    public interface DownloadResultConsumer {
        void consume(long ptr, long size);
    }

    private final AllocationArena allocationArena = new AllocationArena();
    private final GlPersistentMappedBuffer downloadBuffer;

    private final Deque<DownloadFrame> frames = new ArrayDeque<>();
    private ArrayList<DownloadData> pending = new ArrayList<>();

    public DownloadStream(long size) {
        this.downloadBuffer = new GlPersistentMappedBuffer(size, GL_MAP_READ_BIT);//|GL_MAP_COHERENT_BIT
        this.allocationArena.setLimit(size);
    }

    //Pulls the entire buffer from the gpu
    public void download(GlBuffer buffer, DownloadResultConsumer resultConsumer) {
        this.download(buffer, 0, buffer.size(), resultConsumer);
    }

    public void download(GlBuffer buffer, Consumer<MemoryBuffer> resultConsumer) {
        this.download(buffer, 0, buffer.size(), resultConsumer);
    }

    public void download(GlBuffer buffer, long downloadOffset, long size, Consumer<MemoryBuffer> consumer) {
        this.download(buffer, downloadOffset, size, (ptr,size2)-> {
            consumer.accept(MemoryBuffer.createUntrackedUnfreeableRawFrom(ptr, size));
        });
    }

    public void download(GlBuffer buffer, long downloadOffset, long size, DownloadResultConsumer resultConsumer) {
        if (size <= 0 || size > this.downloadBuffer.size() || downloadOffset < 0 || downloadOffset > buffer.size() - size) {
            throw new IllegalArgumentException("Invalid download range");
        }
        long addr = this.allocationArena.alloc((int) size);
        if (addr == SIZE_LIMIT) this.commit();
        // 只等待最早一帧，腾出足够空间就继续提交。
        while (addr == SIZE_LIMIT && !this.frames.isEmpty()) {
            this.frames.peekFirst().fence.await();
            this.tick();
            addr = this.allocationArena.alloc((int) size);
        }
        if (addr == SIZE_LIMIT) throw new IllegalStateException("Download buffer full");

        // 源缓冲可能立刻被覆盖，复制不能延迟到帧尾。
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        glCopyNamedBufferSubData(buffer.id, this.downloadBuffer.id, downloadOffset, addr, size);
        glMemoryBarrier(GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
        this.pending.add(new DownloadData(addr, size, resultConsumer));
    }

    public void commit() {
        if (this.pending.isEmpty()) return;
        this.frames.add(new DownloadFrame(new GlFence(), this.pending));
        this.pending = new ArrayList<>();
    }

    public void tick() {
        this.commit();
        while (!this.frames.isEmpty()) {
            //Since the ordering of frames is the ordering of the gl commands if we encounter an unsignaled fence
            // all the other fences should also be unsignaled
            if (!this.frames.peek().fence.signaled()) {
                break;
            }

            var frame = this.frames.pop();
            try {
                for (var data : frame.data) {
                    data.resultConsumer.consume(this.downloadBuffer.addr() + data.downloadStreamOffset, data.size);
                }
            } finally {
                this.release(frame);
            }
        }
    }

    private void release(DownloadFrame frame) {
        for (var data : frame.data) this.allocationArena.free(data.downloadStreamOffset);
        frame.fence.free();
    }

    public void waitDiscard() {
        this.commit();
        if (this.frames.isEmpty()) return;
        this.frames.peekLast().fence.await();
        while (!this.frames.isEmpty()) this.release(this.frames.pop());
    }

    public void flushWaitClear() {
        this.commit();
        if (this.frames.isEmpty()) return;
        this.frames.peekLast().fence.await();
        this.tick();
        if (!this.pending.isEmpty()) throw new IllegalStateException("Download queued during shutdown");
    }

    private record DownloadFrame(GlFence fence, ArrayList<DownloadData> data) {}
    private record DownloadData(long downloadStreamOffset, long size, DownloadResultConsumer resultConsumer) {}


    // Global download stream
    public static final DownloadStream INSTANCE = new DownloadStream(1<<25);//32 mb download buffer
}
