package me.cortex.voxy.commonImpl.compat.littletiles;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat.SectionSnapshot;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** 每个世界独立维护，入队顺序决定同坐标最终版本。 */
public final class LittleTilesIndex {
    private final SectionStorage storage;
    private final Long2ObjectOpenHashMap<Object> pending = new Long2ObjectOpenHashMap<>();
    private final Stripe[] stripes = new Stripe[32];
    private final boolean persistent;
    private volatile boolean ready;

    private static final class Stripe {
        // 每条带最多保留16个小快照，命中后精确比较。
        final SectionSnapshot[] recent = new SectionSnapshot[16];
        final LongOpenHashSet present = new LongOpenHashSet();
        volatile LongOpenHashSet removed;
        final Long2ObjectOpenHashMap<SectionSnapshot> failed = new Long2ObjectOpenHashMap<>();
    }

    public LittleTilesIndex(SectionStorage storage) {
        this.storage = storage;
        for (int i = 0; i < stripes.length; i++) stripes[i] = new Stripe();
        persistent = storage.supportsAuxTable(LittleTilesStore.TABLE);
        ready = !persistent;
    }

    private Stripe stripe(long key) {
        return stripes[(int) it.unimi.dsi.fastutil.HashCommon.mix(key) & 31];
    }

    public synchronized void register(long key, Object task) {
        pending.put(key, task);
    }

    public synchronized void finish(long key, Object task) {
        if (pending.get(key) == task) pending.remove(key);
    }

    private synchronized boolean current(long key, Object task) {
        return pending.get(key) == task;
    }

    public boolean baseline(long key) {
        var s = stripe(key);
        synchronized (s) {
            var removed = s.removed;
            if (removed != null && removed.contains(key)) return false;
            s.present.add(key);
            return true;
        }
    }

    public void complete() {
        ready = true;
        for (var s : stripes) s.removed = null;
    }

    void apply(long key, Object task, SectionSnapshot snapshot, LevelChunkSection section, int x, int y, int z) {
        var s = stripe(key);
        synchronized (s) {
            if (!current(key, task)) return;
            boolean restore = snapshot == null && LittleTilesCompat.hasTiles(section);
            if (restore) {
                snapshot = s.failed.get(key);
                if (snapshot == null && persistent) snapshot = LittleTilesStore.load(storage, x, y, z);
                if (snapshot == null) return;
            } else if (snapshot == null) {
                if (!s.present.contains(key)) {
                    if (ready) return;
                    try {
                        if (storage.getAux(LittleTilesStore.TABLE, key) == null) return;
                    } catch (RuntimeException failure) {
                        me.cortex.voxy.common.Logger.error("Checking LittleTiles section " + key, failure);
                        return;
                    }
                }
                snapshot = LittleTilesCompat.empty(x, y, z);
            }
            var filtered = LittleTilesCompat.retainPresentHolders(snapshot, section);
            LittleTilesCompat.activate(filtered);
            boolean write = !restore || filtered != snapshot;
            boolean saved;
            if (write) saved = persist(s, key, filtered);
            else {
                if (!filtered.empty()) s.present.add(key);
                saved = !s.failed.containsKey(key);
            }
            LittleTilesCompat.publish(storage, filtered, saved);
        }
    }

    // 新存储的实时任务始终优先于迁移数据。
    public synchronized boolean reserveMigration(long key, SectionSnapshot snapshot) {
        return pending.putIfAbsent(key, snapshot) == null;
    }

    public void migrate(long key, SectionSnapshot token, SectionSnapshot snapshot) {
        var s = stripe(key);
        try {
            synchronized (s) {
                if (!current(key, token) || snapshot == null) return;
                boolean saved = persist(s, key, snapshot);
                LittleTilesCompat.publish(storage, snapshot, saved);
            }
        } finally {
            finish(key, token);
        }
    }

    private boolean persist(Stripe s, long key, SectionSnapshot snapshot) {
        if (snapshot.empty()) {
            s.present.remove(key);
            if (!ready) {
                var removed = s.removed;
                if (removed == null) s.removed = removed = new LongOpenHashSet();
                removed.add(key);
            }
        } else {
            s.present.add(key);
            var removed = s.removed;
            if (removed != null) removed.remove(key);
        }
        if (!persistent) return false;
        int slot = (int) (it.unimi.dsi.fastutil.HashCommon.mix(key) >>> 5) & 15;
        var previous = s.recent[slot];
        if (previous != null && previous.sx() == snapshot.sx() && previous.sy() == snapshot.sy()
                && previous.sz() == snapshot.sz() && previous.sameContent(snapshot)) return true;
        s.recent[slot] = null;
        boolean ok = LittleTilesStore.save(storage, snapshot);
        if (ok && !snapshot.empty() && snapshot.data().boxes().length * 8L
                + snapshot.data().groups().length * 4L + snapshot.materials().size() * 40L + 1024 <= 16384) {
            s.recent[slot] = snapshot;
        }
        if (ok) s.failed.remove(key);
        else s.failed.put(key, snapshot);
        return ok;
    }

    public void retryFailed() {
        for (var s : stripes) synchronized (s) {
            s.failed.values().removeIf(snapshot -> LittleTilesStore.save(storage, snapshot));
        }
    }
}
