package com.airplay.android.server;

import java.util.Arrays;

/** Fixed-size history of exact RTP copies; owned exclusively by the UDP receive thread. */
final class RtpPacketHistory {
    private final long[] ids = new long[256];
    private final int[] generations = new int[256];
    RtpPacketHistory() { Arrays.fill(generations, Integer.MIN_VALUE); }
    boolean markNew(int sequence, long timestamp, int generation) {
        int slot = sequence & 255;
        long id = ((sequence & 65535L) << 32) | (timestamp & 0xffffffffL);
        if (generations[slot] == generation && ids[slot] == id) return false;
        generations[slot] = generation;
        ids[slot] = id;
        return true;
    }
}
