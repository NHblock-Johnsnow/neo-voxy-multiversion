package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.common.util.AllocationArena;
import java.util.ArrayList;

import static org.lwjgl.opengl.GL45C.*;

/** 同页网格共用顶点和索引绑定，最后一个网格卸载时释放整页。 */
final class StaticMeshPage {
    private static final int CAPACITY = (8 << 20) / DistantMesh.STRIDE;
    private static final ArrayList<StaticMeshPage> pages = new ArrayList<>();
    private final AllocationArena arena = new AllocationArena();
    final int buffer = glCreateBuffers();
    final int vao;
    static long allocated, used;
    private int available, largestPossible;
    int offset;

    private StaticMeshPage(int size) {
        available = largestPossible = size;
        allocated += (long) size * DistantMesh.STRIDE;
        arena.setLimit(size);
        glNamedBufferData(buffer, (long) size * DistantMesh.STRIDE, GL_STATIC_DRAW);
        vao = DistantMesh.createVao(buffer);
        glVertexArrayAttribFormat(vao, 7, 3, GL_FLOAT, false, 0);
        glVertexArrayAttribBinding(vao, 7, 1);
        glVertexArrayBindingDivisor(vao, 1, 1);
    }

    static StaticMeshPage allocate(int vertices) {
        if (vertices > CAPACITY / 2) return null;
        for (int i = pages.size() - 1; i >= 0; i--) {
            var page = pages.get(i);
            if (page.largestPossible >= vertices && page.reserve(vertices)) return page;
        }
        // 小场景从256 KiB开始，按需增长到每页8 MiB。
        int target = CAPACITY >> Math.max(0, 5 - pages.size() * 2);
        int capacity = Math.max(target, vertices);
        var page = new StaticMeshPage(capacity);
        pages.add(page);
        page.reserve(vertices);
        return page;
    }

    private boolean reserve(int vertices) {
        offset = (int) arena.alloc(vertices);
        if (offset == AllocationArena.SIZE_LIMIT) {
            largestPossible = vertices - 1;
            return false;
        }
        used += (long) vertices * DistantMesh.STRIDE;
        available -= vertices;
        largestPossible = Math.min(largestPossible, available);
        return true;
    }

    void release(int vertex) {
        int freed = (int) arena.free(vertex);
        available += freed;
        largestPossible = available;
        used -= (long) freed * DistantMesh.STRIDE;
        if (arena.getSize() != 0) return;
        allocated -= (long) available * DistantMesh.STRIDE;
        pages.remove(this);
        glDeleteVertexArrays(vao);
        glDeleteBuffers(buffer);
    }
}
