package me.cortex.voxy.client;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.List;

public class RenderStatistics {
    public static boolean enabled = false;

    public static final int[] hierarchicalTraversalCounts = new int[WorldEngine.MAX_LOD_LAYER+1];
    public static final int[] hierarchicalRenderSections = new int[WorldEngine.MAX_LOD_LAYER+1];
    public static final int[] visibleSections = new int[WorldEngine.MAX_LOD_LAYER+1];
    public static final int[] quadCount = new int[WorldEngine.MAX_LOD_LAYER+1];


    public static void addDebug(List<String> debug) {
        if (!enabled) {
            return;
        }
        debug.add(format("HTC", hierarchicalTraversalCounts));
        debug.add(format("HRS", hierarchicalRenderSections));
        debug.add(format("VS", visibleSections));
        debug.add(format("QC", quadCount));
    }

    private static String format(String name, int[] counts) {
        var line = new StringBuilder(64).append(name).append(": [");
        for (int i = counts.length - 1; i >= 0; i--) {
            line.append(counts[i]);
            if (i != 0) line.append(", ");
        }
        return line.append(']').toString();
    }
}
