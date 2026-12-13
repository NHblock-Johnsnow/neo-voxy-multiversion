package me.cortex.voxy.client.compat;

import net.neoforged.neoforge.client.event.ClientTickEvent;

/** 每个联动保留首次上传，额外上传共享当刻剩余额度。 */
public final class MeshUploadBudget {
    private static ClientTickEvent.Post tick;
    private static boolean extraUsed;
    private static int uploads;
    private static long bytes;

    private MeshUploadBudget() {}

    public static boolean allow(ClientTickEvent.Post event, int completed) {
        if (event != tick) {
            tick = event;
            extraUsed = false;
            uploads = 0;
            bytes = 0;
        }
        return completed == 0 || (!extraUsed && bytes < (4L << 20));
    }

    public static void record(int completed, long size) {
        if (completed != 0) extraUsed = true;
        uploads++;
        bytes += size;
    }

    public static String debug() {
        return " upload jobs/KiB " + uploads + "/" + (bytes >> 10);
    }
}
