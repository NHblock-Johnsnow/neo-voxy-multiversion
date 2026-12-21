package me.cortex.voxy.api;

import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.util.function.Consumer;

/** A client-side block entity model. Capture on the game thread; never retain a live world,
 * block entity, mutable tag, baked model or atlas handle. All other callbacks must be thread safe. */
public interface SectionModelProvider {
    /** Null means data is not ready: retain a compatible saved model, or leave the terrain intact. */
    Model capture(BlockEntity entity);
    Model decode(byte[] payload) throws IOException;

    /** Distance from the camera in blocks at which to bake only representative cubes.
     * Zero keeps the native mesh LOD pipeline. Read on the client thread, once per tick. */
    default int detailDistance() { return 0; }

    /** Allow projection-based refinement inside the zoomed camera frustum. */
    default boolean zoomBoost() { return true; }

    /** Disable voxel simplification for thin geometry which must keep its silhouette. */
    default boolean nativeLod() { return true; }

    /** Immutable value. Equal models share a dictionary entry. Version the payload in encode(). */
    interface Model {
        byte[] encode() throws IOException;
        void materials(Consumer<Material> sink);
        void emit(VertexSink sink);
        /** Optional absolute position of another raw model from this provider. One hop only. */
        default BlockPos dependency() { return null; }
        /** Return a bake-only view using the dependency. Never replaces the persisted snapshot.
         * The original model is used when the referenced position is absent. */
        default Model resolve(Model dependency) { return this; }
        /** Optional distant material. Null keeps the whole section on the native mesh path. */
        default Material coarseMaterial() { return null; }
    }

    /** ARGB paint, with optional vanilla block tint. Materials must be declared before emission. */
    record Material(BlockState state, int argb, boolean tint) {}

    /** Emit groups of four vertices in block-local units; UVs are relative to the face sprite.
     * Repeat vertex 3 for a triangle. No GL calls or live world queries are allowed here. */
    @FunctionalInterface
    interface VertexSink {
        void vertex(Material material, Direction face, float x, float y, float z, float u, float v);
    }
}
