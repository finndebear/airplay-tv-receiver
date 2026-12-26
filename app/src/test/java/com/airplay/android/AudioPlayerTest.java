package com.airplay.android;

import android.media.AudioTimestamp;
import android.media.AudioTrack;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;

public class AudioPlayerTest {
    private static final int RATE = 44100;
    private static final int START = RATE / 5;
    private static final int CAPACITY = RATE * 240 / 1000;
    private static final byte[] PACKET = new byte[480 * 4];

    private static final class Track extends AudioTrack {
        long now = 2_000_000_000L;
        int calls, zerosBeforeReady, starts, pauses, underruns, requestedBuffer;
        int allowance = Integer.MAX_VALUE;
        Track() { super(3, RATE, 12, 2, 4096, 1); }
        @Override public int write(byte[] data, int offset, int length, int mode) {
            calls++;
            if (zerosBeforeReady > 0) { zerosBeforeReady--; return 0; }
            int n = Math.min(allowance, length);
            allowance -= n;
            return n;
        }
        @Override public int getPlaybackHeadPosition() { return 0; }
        @Override public void play() { starts++; allowance = Integer.MAX_VALUE; }
        @Override public void pause() { pauses++; }
        @Override public int getUnderrunCount() { return underruns; }
        @Override public int setBufferSizeInFrames(int frames) {
            requestedBuffer = frames;
            return frames;
        }
        @Override public boolean getTimestamp(AudioTimestamp out) {
            out.nanoTime = now;
            out.framePosition = 0;
            return true;
        }
    }

    private final Track track = new Track();
    private final AudioPlayer player = new AudioPlayer(RATE, 2, track, () -> track.now, ns -> track.now += ns);

    @After public void reset() { AvSync.reset(); }

    private void start() {
        player.play(new byte[START * 4], 0);
        assertEquals(1, track.starts);
        track.calls = 0;
    }

    private void expect(String metric, Object value) {
        StringWriter out = new StringWriter();
        player.dump(new PrintWriter(out));
        assertTrue(out.toString(), out.toString().lines().anyMatch(line -> line.equals(metric + "=" + value)));
    }

    @Test public void stalledHeadNeverPreventsTheWriteThatRestartsAudioTrack() {
        player.play(new byte[100000 * 4], 0);
        player.play(PACKET, -1);
        assertEquals(2, track.calls);
        expect("audio_frames_written", 100480);
    }

    @Test(timeout = 2000) public void fullNativeRingCannotAdvanceAudioClock() {
        AvSync.setAudioRate(RATE);
        AvSync.setAdjustmentMs(0);
        AvSync.onAudioSync(0, 100000);
        start();
        // Reach the clock polling interval with no new sender timestamps.
        for (int i = 0; i < 98; i++) player.play(PACKET, -1);
        track.allowance = 0;
        player.play(PACKET, RATE);
        assertTrue(track.now >= 2_250_000_000L);
        expect("audio_frames_written", START + 98 * 480);
        expect("audio_packets_dropped", 1);
        assertEquals(track.now, AvSync.localNanosForSenderUs(100000));
    }

    @Test(timeout = 2000) public void partialWriteCountsOnlyAcceptedPcmFrames() {
        start();
        track.allowance = 192;
        player.play(PACKET, 0);
        assertTrue(track.calls >= 2);
        expect("audio_frames_written", START + 48);
        expect("audio_packets_dropped", 1);
    }

    @Test public void temporarilyFullBufferIsRetriedWithoutDroppingThePacket() {
        start();
        track.zerosBeforeReady = 2;
        player.play(PACKET, 0);
        assertEquals(3, track.calls);
        assertEquals(2_008_000_000L, track.now);
        expect("audio_frames_written", START + 480);
        expect("audio_packets_dropped", 0);
    }

    @Test public void partialPrefillStartsPlaybackBeforeWritingTheRestOfThePacket() {
        player.play(new byte[(START - 436) * 4], 0);
        track.allowance = 436 * 4;
        player.play(PACKET, 0);
        assertEquals(1, track.starts);
        assertEquals(3, track.calls);
        expect("audio_frames_written", START + 44);
        expect("audio_packets_dropped", 0);
    }

    @Test public void underrunRebuildsTheReserveBeforeResumingWithoutDroppingPcm() {
        start();
        track.underruns = 1;
        player.play(PACKET, 0);
        assertEquals(1, track.pauses);
        assertEquals(1, track.starts);
        expect("audio_playback_started", false);
        player.play(new byte[(CAPACITY - 480) * 4], 480);
        assertEquals(1, track.pauses);
        assertEquals(2, track.starts);
        expect("audio_frames_written", START + CAPACITY);
        expect("audio_packets_dropped", 0);
    }

    @Test public void activeUnderrunGrowsTheReserveButNeverPastCapacity() {
        start();
        for (int i = 1; i <= 2; i++) {
            track.underruns = i;
            player.play(new byte[CAPACITY * 4], 0);
            assertEquals(CAPACITY, track.requestedBuffer);
            assertEquals(i + 1, track.starts);
        }
    }

    @Test public void resumingAfterNormalSilenceDoesNotGrowTheBuffer() {
        start();
        track.now += 1_000_000_000L;
        track.underruns = 1;
        player.play(new byte[START * 4], 0);
        assertEquals(0, track.requestedBuffer);
        assertEquals(2, track.starts);
    }

    @Test public void isolatedSoundIsPaddedOnceAfterDeadline() {
        player.play(PACKET, 0);
        track.now += 210_000_000L;
        player.startShortSound();
        assertEquals(0, track.starts);
        track.now += 20_000_000L;
        player.startShortSound();
        player.startShortSound();
        assertEquals(1, track.starts);
        expect("audio_frames_written", START);
    }

    @Test public void stableStreamOnlyReclaimsExtraReserve() {
        start();
        track.underruns = 1;
        player.play(new byte[CAPACITY * 4], 0);
        for (int i = 0; i < 2000; i++) {
            player.play(new byte[4], 0);
            track.now += 400_000_000L;
        }
        assertEquals(START, track.requestedBuffer);
    }
}
