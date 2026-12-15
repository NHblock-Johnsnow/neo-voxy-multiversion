package me.cortex.voxy.client.compat.create;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

public interface CarriageSnapshotId {
    record Cached(UUID trainId, int index, UUID id) {}

    UUID voxy$snapshotId(UUID trainId, int index);

    static UUID create(UUID trainId, int index) {
        return UUID.nameUUIDFromBytes((trainId + ":" + index).getBytes(StandardCharsets.UTF_8));
    }
}
