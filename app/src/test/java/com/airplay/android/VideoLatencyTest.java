package com.airplay.android;

import android.view.Surface;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

public class VideoLatencyTest {
    private static final byte[] CONFIG = {0, 0, 0, 1, 0x67};
    private static final byte[] IDR = {0, 0, 0, 1, 0x65};
    private static final byte[] DELTA = {0, 0, 0, 1, 0x41};

    private static final class Codec implements VideoCodec {
        final List<Long> timestamps = new ArrayList<>();
        Runnable timer;
        long delayMs;
        int closed, released;
        boolean reject, rejectSurface;

        public void start() {}
        public String getName() { return "fake"; }
        public String tuning() { return "standard"; }
        public void setOutputSurface(Surface surface) {
            if (rejectSurface) throw new IllegalStateException("surface unavailable");
        }
        public ByteBuffer getInputBuffer(int index) { return ByteBuffer.allocate(128); }
        public void submit(int index, int size, long pts) {
            if (reject) throw new IllegalStateException("stopped");
            timestamps.add(pts);
        }
        public void releaseOutput(int index, boolean render, long now) { released++; }
        public void schedule(Runnable work, long ms) {
            assertNull(timer);
            timer = work;
            delayMs = ms;
        }
        public void cancel(Runnable work) { if (timer == work) timer = null; }
        public void close() { closed++; }
    }

    private long now = 1_000_000_000L;
    private Codec codec;
    private final VideoDecoderSession session = new VideoDecoderSession(
            () -> now, (owner, w, h, surface) -> codec = new Codec());

    @Before public void start() {
        AvSync.setAdjustmentMs(0);
        session.onSpsPpsData(CONFIG);
        session.inputAvailable(codec, 0);
        assertEquals(List.of(0L), codec.timestamps);
    }

    @After public void stop() {
        session.close();
        AvSync.reset();
    }

    private void expect(String metric, Object value) {
        StringWriter out = new StringWriter();
        session.dump(new PrintWriter(out));
        assertTrue(out.toString(), out.toString().lines().anyMatch(line -> line.equals(metric + "=" + value)));
    }

    private void enqueueForSync() {
        session.setLowLatencyMode(false);
        AvSync.onAudioPresenting(now, 800_000L);
        session.inputAvailable(codec, 1);
        session.onVideoData(IDR, 1_000_000L);
        assertEquals(200, codec.delayMs);
        assertEquals(1, codec.timestamps.size());
    }

    @Test public void interactiveModeCancelsAudioWaitAndKeepsReferences() {
        enqueueForSync();
        session.setLowLatencyMode(true);
        assertNull(codec.timer);
        assertEquals(List.of(0L, 1_000_000L), codec.timestamps);
        now += 9_000_000;
        session.outputAvailable(codec, 1, 1_000_000L);
        expect("receive_to_decode_p50_ms", 9);
        expect("sync_hold_ns", 0);
        expect("codec_inflight", 0);
        expect("awaiting_idr", false);
    }

    @Test public void scheduledInputUsesCaptureTimeAndReleasesAtAudioDeadline() {
        enqueueForSync();
        now += codec.delayMs * 1_000_000;
        codec.timer.run();
        assertEquals(List.of(0L, 1_000_000L), codec.timestamps);
        expect("queue_max_ns", 200_000_000);
        expect("pending_bytes", 0);
    }

    @Test public void tcpBurstAfterStaticDesktopKeepsEveryReferencePicture() {
        session.inputAvailable(codec, 1);
        session.onVideoData(IDR, 10);
        session.outputAvailable(codec, 1, 1_000_000L);
        now += 10_000_000_000L;
        for (int i = 0; i < 5; i++) session.onVideoData(DELTA, 11 + i);
        session.setLowLatencyMode(false);
        expect("pending_frames", 5);
        expect("pending_bytes", 25);
        expect("awaiting_idr", false);
        for (int i = 0; i < 5; i++) session.inputAvailable(codec, i);
        assertEquals(7, codec.timestamps.size());
        assertEquals(11_000_004L, (long) codec.timestamps.get(6));
        expect("frames_dropped", 0);
    }

    @Test public void firstDeltaIsDiscardedUntilIdr() {
        session.inputAvailable(codec, 1);
        session.onVideoData(DELTA, 10);
        expect("awaiting_idr", true);
        session.onVideoData(IDR, 11);
        assertEquals(2, codec.timestamps.size());
        expect("frames_dropped", 1);
    }

    @Test public void failedSubmissionRebuildsOnceAndIgnoresOldCallbacks() {
        Codec old = codec;
        old.reject = true;
        session.inputAvailable(old, 1);
        session.onVideoData(IDR, 10);
        session.onVideoData(IDR, 11);
        assertNotSame(old, codec);
        assertEquals(1, old.closed);
        session.inputAvailable(old, 1);
        session.outputAvailable(old, 1, 1_000_000L);
        session.codecFailed(old);
        expect("pending_frames", 2);
        expect("frames_decoded", 0);
        expect("frames_dropped", 1);
        session.inputAvailable(codec, 0);
        session.inputAvailable(codec, 1);
        assertEquals(List.of(0L, 1_000_001L), codec.timestamps);
    }

    @Test public void brokenReferenceChainRequiresNewKeyframe() {
        session.codecFailed(codec);
        assertThrows(IllegalStateException.class, () -> session.onVideoData(DELTA, 12));
    }

    @Test public void failedStartupRetriesOnIdrAndSignalsPersistentFailure() {
        int[] attempts = {0};
        VideoDecoderSession retry = new VideoDecoderSession(() -> now, (owner, w, h, surface) -> {
            if (++attempts[0] == 1) throw new IllegalStateException("codec busy");
            return codec = new Codec();
        });
        VideoDecoderSession unavailable = new VideoDecoderSession(() -> now, (owner, w, h, surface) -> {
            throw new IllegalStateException("no codec");
        });
        try {
            retry.onSpsPpsData(CONFIG);
            retry.onVideoData(IDR, 10);
            assertEquals(2, attempts[0]);
            retry.inputAvailable(codec, 0);
            retry.inputAvailable(codec, 1);
            assertEquals(List.of(0L, 1_000_000L), codec.timestamps);

            unavailable.onSpsPpsData(CONFIG);
            assertThrows(IllegalStateException.class, () -> unavailable.onVideoData(IDR, 10));
        } finally {
            retry.close();
            unavailable.close();
        }
    }

    @Test public void failedSurfaceSwapRetiresCodecAndWaitsForIdrBeforeRebuilding() {
        Codec old = codec;
        List<Integer> widths = new ArrayList<>();
        session.setVideoSizeListener((width, height) -> widths.add(width));
        session.outputSize(old, 1280, 720);
        old.rejectSurface = true;
        session.setSurface(new Surface((android.graphics.SurfaceTexture) null));
        assertSame(old, codec);
        assertEquals(1, old.closed);
        session.inputAvailable(old, 0);
        session.onVideoData(IDR, 10);
        assertNotSame(old, codec);
        session.inputAvailable(codec, 0);
        session.inputAvailable(codec, 1);
        session.outputSize(codec, 1280, 720);
        assertEquals(List.of(1280, 1280), widths);
        assertEquals(List.of(0L, 1_000_000L), codec.timestamps);
        assertEquals(1, old.closed);
    }

    @Test public void oversizedPictureCannotKeepTheReaderBlocked() {
        session.inputAvailable(codec, 1);
        session.onVideoData(java.util.Arrays.copyOf(IDR, 129), 10);
        expect("oversize_inputs", 1);
        expect("pending_bytes", 0);
        assertThrows(IllegalStateException.class, () -> session.onVideoData(IDR, 11));
    }

    @Test public void closeCancelsWorkAndLateCallbacksCannotReviveDecoder() {
        enqueueForSync();
        session.close();
        session.close();
        session.inputAvailable(codec, 0);
        session.outputAvailable(codec, 1, 1);
        assertNull(codec.timer);
        assertEquals(1, codec.closed);
        assertEquals(0, codec.released);
        expect("pending_frames", 0);
    }
}
