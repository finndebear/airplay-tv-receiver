package com.airplay.android;

import org.junit.Test;
import static org.junit.Assert.*;

public class AudioReserveTest {
    @Test public void burstThenTemporaryDipDoesNotChangeRate() {
        AudioReserve reserve = new AudioReserve(44100);
        assertEquals(0, reserve.rate(1, 8500, 8820));
        assertEquals(0, reserve.rate(1_000_000_001L, 3000, 8820));
        assertEquals(44100, reserve.rate(2_000_000_001L, 4000, 8820));
    }

    @Test public void driftingClocksStayBoundedForFourHours() {
        AudioReserve reserve = new AudioReserve(44100);
        double frames = 8000;
        int rate = 44100;
        for (long sec = 0; sec < 14400; sec++) {
            int target = reserve.rate(1 + sec * 1_000_000_000L, (long) frames, 8820);
            if (target > 0) rate = target;
            assertTrue(rate >= 44056 && rate <= 44100);
            // Simulate 100 ppm output drift, then 500 ppm.
            frames += 44100 - rate - (sec < 7200 ? 4.41 : 22.05);
            assertTrue(frames >= 7300 && frames <= 8820);
        }
    }

    @Test public void recoveryReturnsToNormalAndIgnoresOldSamples() {
        AudioReserve reserve = new AudioReserve(48000);
        reserve.rate(1, 1000, 9600);
        assertEquals(47952, reserve.rate(2_000_000_001L, 3000, 9600));
        reserve.rate(3_000_000_001L, 1000, 9600);
        assertEquals(0, reserve.rate(9_000_000_001L, 9500, 9600));
        assertEquals(48000, reserve.rate(11_000_000_001L, 9000, 9600));
    }
}
