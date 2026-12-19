package me.cortex.voxy.client.core.rendering.util;


import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import me.cortex.voxy.common.util.AllocationArena;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;

import static org.lwjgl.opengl.ARBMapBufferRange.GL_MAP_READ_BIT;
import static org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;

//Special download stream which allows access to the download buffer directly
public class RawDownloadStream {
    //NOTE: after the callback returns the pointer is no longer valid for client use
    public interface IDownloadCompletedCallback{void accept(long ptr);}
    private record DownloadFragment(int allocation, IDownloadCompletedCallback callback){}
    private record DownloadFrame(GlFence fence, DownloadFragment[] fragments) {}

    private final GlPersistentMappedBuffer downloadBuffer;
    private boolean closing;
    private final AllocationArena allocationArena = new AllocationArena();
    private final ArrayList<DownloadFragment> frameFragments = new ArrayList<>();
    private final Deque<DownloadFrame> frames = new ArrayDeque<>();

    public RawDownloadStream(int size) {
        this.downloadBuffer = new GlPersistentMappedBuffer(size, GL_MAP_READ_BIT|GL_MAP_COHERENT_BIT).name("RawDownloadStream");
        this.allocationArena.setLimit(size);
    }

    public int download(int size, IDownloadCompletedCallback callback) {
        if (this.closing) throw new IllegalStateException("Raw download stream closed");
        if (size <= 0 || size > this.downloadBuffer.size()) throw new IllegalArgumentException("Invalid download size");
        int allocation = (int) this.allocationArena.alloc(size);
        if (allocation == AllocationArena.SIZE_LIMIT) this.submit();
        while (allocation == AllocationArena.SIZE_LIMIT && !this.frames.isEmpty()) {
            this.frames.peekFirst().fence.await();
            this.tick();
            allocation = (int) this.allocationArena.alloc(size);
        }
        if (allocation == AllocationArena.SIZE_LIMIT) throw new IllegalStateException("Raw download buffer full");
        this.frameFragments.add(new DownloadFragment(allocation, callback));
        return allocation;
    }

    //Creates a new "frame" for previously allocated downloads and enqueues a fence
    // also invalidates all previous download pointers from this instance
    public void submit() {
        if (!this.frameFragments.isEmpty()) {
            var fragments = this.frameFragments.toArray(new DownloadFragment[0]);
            this.frameFragments.clear();
            this.frames.add(new DownloadFrame(new GlFence(), fragments));
        }
    }

    public void tick() {
        this.submit();

        while (!this.frames.isEmpty()) {
            //If the first element is not signaled, none of the others will be signaled so break
            if (!this.frames.peek().fence.signaled()) {
                break;
            }
            var frame = this.frames.poll();
            try {
                for (var fragment : frame.fragments) {
                    fragment.callback.accept(this.downloadBuffer.addr() + fragment.allocation);
                }
            } finally {
                for (var fragment : frame.fragments) this.allocationArena.free(fragment.allocation);
                frame.fence.free();
            }
        }
    }

    public int getBufferId() {
        return this.downloadBuffer.id;
    }

    public void free() {
        this.closing = true;
        this.submit();
        if (!this.frames.isEmpty()) this.frames.peekLast().fence.await();
        try {
            this.tick();
        } finally {
            // 回调失败时其余帧也已完成，可直接销毁整块映射。
            while (!this.frames.isEmpty()) this.frames.pop().fence.free();
            this.downloadBuffer.free();
        }
    }
}
