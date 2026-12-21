package me.cortex.voxy.client.compat;

import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** 客户端刻末轮转上传。默认每源两个结果，所有源共享字节预算，推迟时保持原队列顺序。 */
public final class MeshUploadBudget<T> {
    private static final int MAX_UPLOADS = 32;
    private static final long LIMIT = 8L << 20;
    private static long deadline;
    private static MeshUploadBudget<?>[] SLOTS = new MeshUploadBudget<?>[4];
    private static int maxPasses;
    private final int perTick;
    private static int count, cursor, uploads, deferred;
    private static long bytes, peak;

    private final ConcurrentLinkedQueue<T> queue;
    private final ToLongFunction<T> prepare;
    private final Consumer<T> upload;
    private final Runnable schedule;
    private final Predicate<T> dropInvalid = this::dropBehindHead;
    private boolean active;
    private T waiting;
    private int age;

    public MeshUploadBudget(ConcurrentLinkedQueue<T> queue, ToLongFunction<T> prepare,
                            Consumer<T> upload, Runnable schedule) {
        this(queue, prepare, upload, schedule, 2);
    }

    public MeshUploadBudget(ConcurrentLinkedQueue<T> queue, ToLongFunction<T> prepare,
                            Consumer<T> upload, Runnable schedule, int perTick) {
        this.perTick = Math.clamp(perTick, 1, MAX_UPLOADS);
        maxPasses = Math.max(maxPasses, this.perTick);
        this.queue = queue;
        this.prepare = prepare;
        this.upload = upload;
        this.schedule = schedule;
        if (count == 0) {
            NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, ClientTickEvent.Post.class, MeshUploadBudget::flush);
        }
        if (count == SLOTS.length) SLOTS = java.util.Arrays.copyOf(SLOTS, count * 2);
        SLOTS[count++] = this;
    }

    public void ready() {
        this.active = true;
    }

    public void reset() {
        this.active = false;
        this.waiting = null;
        this.age = 0;
    }

    private static void flush(ClientTickEvent.Post event) {
        uploads = deferred = 0;
        bytes = 0;
        int first = cursor;
        boolean any = false;
        for (int i = 0; i < count; i++) {
            int index = (cursor + i) % count;
            var slot = SLOTS[index];
            if (!slot.active) continue;
            any = true;
            if (slot.age >= 2 && slot.queue.peek() == slot.waiting) {
                first = index;
                break;
            }
        }
        if (!any) return;
        // Allow batches of small meshes without turning a busy tick into a long GL upload stall.
        deadline = System.nanoTime() + 2_000_000L;
        int next = -1;
        for (int pass = 0; pass < maxPasses; pass++) {
            for (int i = 0; i < count; i++) {
                int index = (first + i) % count;
                var slot = SLOTS[index];
                if (!slot.active || pass >= slot.perTick || (pass != 0 && slot.waiting != null)) continue;
                if (slot.drainOne() && next < 0) next = (index + 1) % count;
            }
        }
        if (next >= 0) cursor = next;
        peak = Math.max(peak, bytes);
        for (int i = 0; i < count; i++) {
            var slot = SLOTS[i];
            if (!slot.active) continue;
            slot.active = false;
            slot.schedule.run();
        }
    }

    private boolean drainOne() {
        for (T result; (result = queue.peek()) != null; ) {
            // 负数表示已清理的失效或失败结果，零字节模型仍需替换旧网格。
            long size = prepare.applyAsLong(result);
            if (size > 0 && uploads != 0 && (uploads >= MAX_UPLOADS || size > LIMIT - bytes || System.nanoTime() >= deadline)) {
                age = waiting == result ? age + 1 : 1;
                waiting = result;
                // 队首推迟时仍清理后续过期结果，及时归还烘焙名额。
                queue.removeIf(dropInvalid);
                deferred++;
                return false;
            }
            queue.poll();
            waiting = null;
            age = 0;
            if (size < 0) continue;
            if (size == 0) {
                upload.accept(result);
                continue;
            }
            bytes += size;
            uploads++;
            upload.accept(result);
            return true;
        }
        return false;
    }

    private boolean dropBehindHead(T result) {
        if (result == waiting) return false;
        long size = prepare.applyAsLong(result);
        if (size > 0) deferred++;
        return size < 0;
    }

    public static String debug() {
        return " upload jobs/KiB " + uploads + "/" + (bytes >> 10)
                + " deferred " + deferred + " peak KiB " + (peak >> 10);
    }
}
