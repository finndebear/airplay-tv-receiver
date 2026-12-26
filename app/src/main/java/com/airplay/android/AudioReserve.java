package com.airplay.android;

/**
 * Correct small differences between sender and mixer clocks before the ring runs dry.
 * Observe the high water mark over many UDP bursts. A single late packet should not
 * change the rate. AudioTrack resamples continuously, with no sample splices or pauses.
 */
final class AudioReserve {
    private final int nominal;
    private long startNs;
    private long peak;

    AudioReserve(int nominal) { this.nominal = nominal; }

    void reset() { startNs = peak = 0; }

    int rate(long nowNs, long queued, int capacity) {
        if (startNs == 0 || nowNs - startNs > 4_000_000_000L) {
            startNs = nowNs;
            peak = 0;
        }
        peak = Math.max(peak, queued);
        if (nowNs - startNs < 2_000_000_000L) return 0;
        // Leave about one packet of headroom. Avoid rate churn within the dead band.
        long missing = (capacity - peak) * 1000 / nominal;
        reset();
        if (missing <= 18) return nominal;
        int ppm = (int) Math.min(1000L, (missing - 18) * 40);
        return nominal - (nominal * ppm + 500000) / 1000000;
    }
}
