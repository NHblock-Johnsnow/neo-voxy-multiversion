package me.cortex.voxy.client.core.rendering.util;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.ArrayDeque;
import java.util.Deque;

import static me.cortex.voxy.common.util.AllocationArena.SIZE_LIMIT;
import static org.lwjgl.opengl.ARBDirectStateAccess.glCopyNamedBufferSubData;
import static org.lwjgl.opengl.ARBMapBufferRange.*;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL42C.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL44.GL_CLIENT_STORAGE_BIT;
import static org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;
import static org.lwjgl.opengl.GL45C.glFlushMappedNamedBufferRange;

public class UploadStream {
    public static final int BASE_ALLOCATION_ALIGNEMENT = Math.max(Capabilities.INSTANCE.ssboBindingAlignment, 16);

    private final AllocationArena allocationArena = new AllocationArena();
    private final GlPersistentMappedBuffer uploadBuffer;

    private final Deque<UploadFrame> frames = new ArrayDeque<>();
    private final LongArrayList thisFrameAllocations = new LongArrayList();
    private final Deque<UploadData> uploadList = new ArrayDeque<>();

    private static final boolean USE_COHERENT = false;

    public UploadStream(long size) {
        this.uploadBuffer = new GlPersistentMappedBuffer(size,GL_CLIENT_STORAGE_BIT|GL_MAP_WRITE_BIT|GL_MAP_UNSYNCHRONIZED_BIT|(USE_COHERENT?GL_MAP_COHERENT_BIT:GL_MAP_FLUSH_EXPLICIT_BIT)).name("UploadStream");
        this.allocationArena.setLimit(size);
    }

    private long caddr = -1;
    private long offset = 0;
    private int committedCount;
    public void upload(GlBuffer buffer, long destOffset, MemoryBuffer data) {//Note: does not free data, nor does it commit
        data.cpyTo(this.upload(buffer, destOffset, data.size));
    }

    public long uploadTo(GlBuffer buffer) {
        return this.upload(buffer, 0, buffer.size());
    }

    public long upload(GlBuffer buffer, long destOffset, long size) {
        if (size <= 0 || size > this.uploadBuffer.size() || destOffset < 0 || destOffset > buffer.size() - size) {
            throw new IllegalArgumentException("Invalid upload range");
        }
        long addr = this.rawUploadAddress((int) size);

        this.uploadList.add(new UploadData(buffer, addr, destOffset, size));

        return this.uploadBuffer.addr() + addr;
    }

    public long rawUpload(int size) {
        return this.uploadBuffer.addr() + this.rawUploadAddress(size);
    }

    public long rawUploadAddress(int size) {
        if (size <= 0) throw new IllegalArgumentException("Invalid upload size");
        size = alignUpAlloc(size);
        if (size <= 0 || size > this.uploadBuffer.size()) throw new IllegalArgumentException("Invalid aligned size");
        long addr;
        if (this.caddr == -1 || !this.allocationArena.expand(this.caddr, size)) {
            if ((!USE_COHERENT)&&this.caddr!=-1) {
                glFlushMappedNamedBufferRange(this.uploadBuffer.id, this.caddr, this.offset);
            }
            this.caddr = this.allocationArena.alloc(size);
            if (this.caddr == SIZE_LIMIT) {
                this.offset = 0;
                while (this.caddr == SIZE_LIMIT && !this.frames.isEmpty()) {
                    this.frames.peekFirst().fence.await();
                    this.releaseFrames();
                    this.caddr = this.allocationArena.alloc(size);
                }
                if (this.caddr == SIZE_LIMIT && this.committedCount != 0) {
                    this.reclaimCommitted();
                    this.caddr = this.allocationArena.alloc(size);
                }
                if (this.caddr == SIZE_LIMIT) throw new IllegalStateException("Upload buffer full with pending writes");
            }
            this.thisFrameAllocations.add(this.caddr);
            this.offset = size;
            addr = this.caddr;
        } else {//Could expand the allocation so just update it
            addr = this.caddr + this.offset;
            this.offset += size;
        }

        if (addr + size > this.uploadBuffer.size()) {
            throw new IllegalStateException();
        }

        return addr;
    }

    public void commit() {
        if ((!USE_COHERENT)&&this.caddr != -1) {
            //Flush this allocation
            glFlushMappedNamedBufferRange(this.uploadBuffer.id, this.caddr, this.offset);
        }

        // 直接供计算着色器读取的分配也必须结束写入。
        this.caddr = -1;
        this.offset = 0;
        this.committedCount = this.thisFrameAllocations.size();
        if (this.uploadList.isEmpty()) return;

        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        //Execute all the copies
        for (var entry : this.uploadList) {
            glCopyNamedBufferSubData(this.uploadBuffer.id, entry.target.id, entry.uploadOffset, entry.targetOffset, entry.size);
        }
        this.uploadList.clear();

        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);//|GL_SHADER_STORAGE_BARRIER_BIT|GL_UNIFORM_BARRIER_BIT //expected + other barriers which may cause issues if not

    }

    private void reclaimCommitted() {
        // 只等待已提交的区域，未提交的指针仍归调用方持有。
        var fence = new GlFence();
        try {
            fence.await();
        } finally {
            fence.free();
        }
        for (int i = 0; i < this.committedCount; i++) {
            this.allocationArena.free(this.thisFrameAllocations.getLong(i));
        }
        this.thisFrameAllocations.removeElements(0, this.committedCount);
        this.committedCount = 0;
    }

    public void tick() {
        this.commit();
        if (!this.thisFrameAllocations.isEmpty()) {
            this.frames.add(new UploadFrame(new GlFence(), new LongArrayList(this.thisFrameAllocations)));
            this.thisFrameAllocations.clear();
            this.committedCount = 0;
        }
        this.releaseFrames();
    }

    private void releaseFrames() {
        while (!this.frames.isEmpty()) {
            //Since the ordering of frames is the ordering of the gl commands if we encounter an unsignaled fence
            // all the other fences should also be unsignaled
            if (!this.frames.peek().fence.signaled()) {
                break;
            }
            //Release all the allocations from the frame
            var frame = this.frames.pop();
            for (int i = 0; i < frame.allocations.size(); i++) this.allocationArena.free(frame.allocations.getLong(i));
            frame.fence.free();
        }
    }

    public long getBaseAddress() {
        return this.uploadBuffer.addr();
    }

    public int getRawBufferId() {
        return this.uploadBuffer.id;
    }

    private record UploadFrame(GlFence fence, LongArrayList allocations) {}
    private record UploadData(GlBuffer target, long uploadOffset, long targetOffset, long size) {}

    //A upload instance instead of passing one around by reference
    // MUST ONLY BE USED ON THE RENDER THREAD
    public static final UploadStream INSTANCE = new UploadStream(1<<26);//64 mb upload buffer

    public static long alignUp(long val, long alignment) {
        return ((val+alignment-1)/alignment)*alignment;
    }
    public static int alignUp(int val, int alignment) {
        return ((val+alignment-1)/alignment)*alignment;
    }
    public static int alignUpAlloc(int val) {
        return ((val+BASE_ALLOCATION_ALIGNEMENT-1)/BASE_ALLOCATION_ALIGNEMENT)*BASE_ALLOCATION_ALIGNEMENT;
    }
}
