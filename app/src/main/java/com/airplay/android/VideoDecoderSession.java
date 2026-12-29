package com.airplay.android;

import android.util.Log;
import android.view.Surface;
import androidx.collection.LongSparseArray;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** All decoder state and callbacks are confined to one mirroring session. */
final class VideoDecoderSession {
    private static final String TAG = "VideoDecoder";
    private final java.util.function.LongSupplier clock;
    private boolean closed;

    private final VideoCodec.Factory codecs;

    VideoDecoderSession(java.util.function.LongSupplier clock) {
        this(clock, AndroidVideoCodec::new);
    }

    VideoDecoderSession(java.util.function.LongSupplier clock, VideoCodec.Factory codecs) {
        this.clock = clock;
        this.codecs = codecs;
    }

    private static final int DEFAULT_WIDTH = 1920;
    private static final int DEFAULT_HEIGHT = 1080;
    /**
     * Access units held between the receiving thread and the codec. Deep enough to ride out a
     * decoder hiccup; dropping is a last resort because it breaks the H.264 reference chain.
     */
    private static final int MAX_PENDING_FRAMES = 40;
    /**
     * Longest a frame may be held back waiting for the sound to catch up. Measured on this TV the
     * hold settles around 300ms, almost all of it the set's own audio output path, so the limit is
     * set well clear of that; it is only there to stop a nonsensical reading freezing the screen.
     * It also has to stay inside {@link #MAX_PENDING_FRAMES} worth of playback, otherwise the held
     * frames overflow the queue and get dropped.
     */
    private static final long MAX_HOLD_NS = 600_000_000L;

    /** Guards decoder state and queues. Stop and release always run outside this lock. */
    private final Object lock = new Object();
    /**
     * Serialises decoder rebuilds, which are triggered both by the surface callbacks and by the
     * receiving thread. Without it two rebuilds can overlap and leak a codec still holding the
     * surface. Held across stop()/release(), so it must never be taken while holding {@link #lock}.
     */
    private final Object lifecycleLock = new Object();
    private Surface sSurface;
    private VideoCodec sDecoder;
    private byte[] sSpsPps;
    private boolean sConfigured;
    /** Set from the codec error callback; the receiving thread rebuilds on the next frame. */
    private boolean sNeedsRestart;
    /** Access units waiting for a codec input buffer, oldest first. */
    private final ArrayDeque<Frame> sPending = new ArrayDeque<>();
    /** Input buffers the codec has handed out and that have nothing to carry yet. */
    private final ArrayDeque<Integer> sFreeInputs = new ArrayDeque<>();

    /** True while a delayed {@link #feed} is already queued, so only one is ever outstanding. */
    private boolean sFeedScheduled;

    private boolean sLowLatency = true;
    private long sLastHoldNs;
    public void setLowLatencyMode(boolean enabled) {
        synchronized (lock) {
            if (sLowLatency == enabled) return;
            sLowLatency = enabled;
            sLastHoldNs = 0;
            // Changing the presentation policy must preserve the H.264 reference chain.
            // Mac senders can use a long GOP: waiting for another IDR can freeze for minutes.
            if (sDecoder != null) {
                sDecoder.cancel(feed);
                sFeedScheduled = false;
            }
            feedCodecLocked();
        }
    }

    private long sLastOutputNs;
    private boolean sAwaitingIdr = true;
    private long sFrameCount;
    private long sDroppedFrames;
    private long sOutputFrames;
    private long sPendingBytes;
    private int sMaxPending;
    private long sLastCodecPtsUs;
    private long sDecodeCount, sDecodeTotalNs, sDecodeMaxNs, sQueueMaxNs, sTimingEvictions;
    private final long[] sDecodeHistogram = new long[512];
    private final LongSparseArray<Timing> sSubmitted = new LongSparseArray<>();

    private volatile VideoHolder.VideoSizeListener sSizeListener;
    // Size announced by the sender in the mirroring header (hint used to configure the decoder)
    private int sHeaderWidth;
    private int sHeaderHeight;
    // Size actually reported by the decoder, this is what the surface must match
    private int sVideoWidth;
    private int sVideoHeight;

    private static final class Timing {
        final long receivedNs, senderUs;
        Timing(Frame frame) { receivedNs = frame.receivedNs; senderUs = frame.senderUs; }
    }

    private long firstSenderUs, firstOutputNs, relativeDriftUs, oldestSinceNs;
    private int oversizeInputs;
    private boolean reconnect;

    private static final class Frame {
        final byte[] data;
        /** Sender NTP time this picture was captured at, or 0 for the parameter sets. */
        final long senderUs;
        final long receivedNs;
        Frame(byte[] data, long senderUs, long receivedNs) {
            this.data = data;
            this.senderUs = senderUs;
            this.receivedNs = receivedNs;
        }
    }

    public void setVideoSizeListener(VideoHolder.VideoSizeListener listener) {
        int width;
        int height;
        synchronized (lock) {
            sSizeListener = listener;
            width = sVideoWidth;
            height = sVideoHeight;
        }
        if (listener != null && width > 0 && height > 0) {
            listener.onVideoSizeChanged(width, height);
        }
    }

    /** Tear down the decoder and all session timing. The UI owns its real surface. */
    void close() {
        synchronized (lifecycleLock) {
            VideoCodec decoder;
            synchronized (lock) {
                closed = true;
                decoder = sDecoder;
                resetDecodeStateLocked();
                sDecoder = null;
                sSpsPps = null;
            }
            if (decoder != null) decoder.close();
        }
        synchronized (lock) {
            if (sHeaderWidth == 0 && sHeaderHeight == 0 && sVideoWidth == 0 && sVideoHeight == 0) {
                return;
            }
            sHeaderWidth = 0;
            sHeaderHeight = 0;
            sVideoWidth = 0;
            sVideoHeight = 0;
        }
        Log.i(TAG, "Session ended, back to the idle screen");
        notifyVideoSize(0, 0);
    }

    public void setSurface(Surface surface) {
        synchronized (lifecycleLock) {
            VideoCodec previous;
            synchronized (lock) {
                if (closed || surface == sSurface) return;
                sSurface = surface;
                if (sDecoder == null) return;
                if (!sNeedsRestart) {
                    try {
                        sDecoder.setOutputSurface(surface);
                        if (surface != null) notifyVideoSize(sVideoWidth > 0 ? sVideoWidth : sHeaderWidth,
                                sVideoHeight > 0 ? sVideoHeight : sHeaderHeight);
                        return;
                    } catch (RuntimeException incompatible) {
                        Log.w(TAG, "Cannot switch decoder surface", incompatible);
                        codecFailed(sDecoder);
                    }
                }
                // Release the old surface now. Only the reader can tell whether the next
                // picture is an IDR suitable for rebuilding the reference chain.
                previous = sDecoder;
                resetDecodeStateLocked();
                sDecoder = null;
                sNeedsRestart = true;
                // HOME restores the idle cover. The replacement must announce its
                // first output size even when it matches the previous surface.
                sVideoWidth = sVideoHeight = 0;
            }
            previous.close();
        }
    }

    private void resetDecodeStateLocked() {
        sConfigured = false;
        sAwaitingIdr = true;
        sLastOutputNs = clock.getAsLong();
        sNeedsRestart = false;
        oldestSinceNs = sLastHoldNs = 0;
        sPending.clear();
        sPendingBytes = 0;
        sSubmitted.clear();
        sFreeInputs.clear();
        if (sDecoder != null) {
            sDecoder.cancel(feed);
        }
        sFeedScheduled = false;
        lock.notifyAll();
    }

    /** Prepare outside the queue lock. The old instance cannot submit callbacks to its successor. */
    private void startDecoder(byte[] spsPps) {
        synchronized (lifecycleLock) {
            VideoCodec previous;
            int width, height;
            synchronized (lock) {
                if (closed) return;
                previous = sDecoder;
                resetDecodeStateLocked();
                sDecoder = null;
                width = sHeaderWidth > 0 ? sHeaderWidth : DEFAULT_WIDTH;
                height = sHeaderHeight > 0 ? sHeaderHeight : DEFAULT_HEIGHT;
            }
            if (previous != null) previous.close();
            if (spsPps == null) return;

            VideoCodec decoder = null;
            try {
                decoder = codecs.create(this, width, height, sSurface);
                synchronized (lock) {
                    sDecoder = decoder;
                    decoder.start();
                    sConfigured = true;
                    // Send SPS/PPS in-band before the first IDR for TV hardware decoders.
                    sPending.addLast(new Frame(spsPps, 0, clock.getAsLong()));
                    sPendingBytes = spsPps.length;
                    feedCodecLocked();
                }
            } catch (Exception failure) {
                synchronized (lock) {
                    resetDecodeStateLocked();
                    sDecoder = null;
                    sNeedsRestart = true;
                }
                if (decoder != null) decoder.close();
                Log.e(TAG, "Failed to start decoder", failure);
            }
        }
    }

    /** Size announced by the sender in the mirroring header, used as a configuration hint. */
    public void onVideoFormat(int width, int height) {
        if (width <= 0 || height <= 0) return;
        boolean announceSize;
        synchronized (lock) {
            if (closed) return;
            if (width == sHeaderWidth && height == sHeaderHeight) return;
            sHeaderWidth = width;
            sHeaderHeight = height;
            // Until the decoder reports its own geometry, trust the sender so the surface
            // already has the right aspect ratio for the very first frames
            announceSize = sVideoWidth <= 0;
        }
        Log.i(TAG, "Sender announced video size " + width + "x" + height);
        if (announceSize) {
            notifyVideoSize(width, height);
        }
    }

    public void onSpsPpsData(byte[] spsPps) {
        synchronized (lock) {
            if (closed) return;
            boolean unchanged = Arrays.equals(sSpsPps, spsPps);
            Log.i(TAG, "Got SPS/PPS, length: " + spsPps.length + ", configured=" + sConfigured
                    + ", changed=" + !unchanged);
            if (sConfigured && unchanged && !sNeedsRestart) {
                return;
            }
            sSpsPps = spsPps;
        }
        // The sender switched resolution (or the codec faulted): rebuild for the new geometry.
        // The next frame is an IDR with SPS/PPS prepended, so decoding resumes cleanly.
        startDecoder(spsPps);
    }

    private void notifyVideoSize(int width, int height) {
        VideoHolder.VideoSizeListener listener = sSizeListener;
        if (listener != null) {
            listener.onVideoSizeChanged(width, height);
        }
    }

    void outputSize(VideoCodec source, int width, int height) {
        synchronized (lock) {
            if (source != sDecoder || sNeedsRestart || (width == sVideoWidth && height == sVideoHeight)) return;
            sVideoWidth = width;
            sVideoHeight = height;
            notifyVideoSize(width, height);
        }
    }

    /** @param senderUs time on the sender's NTP clock at which this picture was captured */
    public void onVideoData(byte[] video, long senderUs) {
        enqueueVideo(video, senderUs, clock.getAsLong(), false);
    }

    private void enqueueVideo(byte[] video, long senderUs, long receivedNs, boolean recovering) {
        byte[] spsPps = null;
        synchronized (lock) {
            if (closed) return;
            long age = oldestAgeLocked(receivedNs);
            if (sLowLatency && age > 750_000_000L) {
                if (oldestSinceNs == 0) oldestSinceNs = receivedNs;
                if (receivedNs - oldestSinceNs > 2_000_000_000L) reconnect = true;
            } else oldestSinceNs = 0;
            if (reconnect) throw new IllegalStateException("Video stream requires a fresh sync frame");
            if (sConfigured && age > 3_000_000_000L && receivedNs - sLastOutputNs > 3_000_000_000L) {
                sNeedsRestart = true;
            }
            if (recovering && (!sConfigured || sNeedsRestart)) {
                throw new IllegalStateException("Decoder unavailable");
            }
            if (sNeedsRestart) {
                spsPps = sSpsPps;
            } else if (!sConfigured) {
                if (sFrameCount == 0) {
                    Log.w(TAG, "onVideoData: decoder not ready, sDecoder=" + (sDecoder != null)
                            + " sConfigured=" + sConfigured);
                }
                return;
            } else {
                sFrameCount++;
                // TCP can deliver several pictures in a burst even when decoding keeps up.
                // Never discard compressed reference pictures to limit presentation latency:
                // macOS may not send another IDR for minutes. Bound the queue with backpressure
                // instead, releasing lock so codec callbacks can drain it while the reader waits.
                VideoCodec decoder = sDecoder;
                while (sConfigured && !sNeedsRestart && sDecoder == decoder
                        && (sPending.size() >= MAX_PENDING_FRAMES
                        || sPendingBytes + video.length > 8 * 1024 * 1024)) {
                    try { lock.wait(20); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (clock.getAsLong() - Math.max(receivedNs, sLastOutputNs) > 3_000_000_000L) {
                        throw new IllegalStateException("Decoder stalled");
                    }
                }
                if (!sConfigured || sDecoder != decoder) return;
                if (sNeedsRestart) return; // The next packet rebuilds the stalled codec.

                if (sAwaitingIdr) {
                    if (!isIdr(video)) { sDroppedFrames++; return; }
                    sAwaitingIdr = false;
                }
                sPending.addLast(new Frame(video, senderUs, receivedNs));
                sPendingBytes += video.length;
                sMaxPending = Math.max(sMaxPending, sPending.size());
                feedCodecLocked();
                return;
            }
        }
        if (!isIdr(video)) throw new IllegalStateException("Decoder recovery needs a key frame");
        startDecoder(spsPps);
        enqueueVideo(video, senderUs, receivedNs, true);
    }

    private long oldestAgeLocked(long nowNs) {
        Frame first = sPending.peekFirst();
        return first == null ? 0 : Math.max(0, nowNs - first.receivedNs);
    }

    private int percentileLocked(int pct) {
        long target = (sDecodeCount * pct + 99) / 100, sum = 0;
        for (int i = 0; i < sDecodeHistogram.length; i++) {
            sum += sDecodeHistogram[i];
            if (sum >= target) return i;
        }
        return sDecodeHistogram.length - 1;
    }

    public void resetMeasurements() {
        synchronized (lock) {
            sDecodeCount = sDecodeTotalNs = sDecodeMaxNs = sQueueMaxNs = sTimingEvictions = 0;
            sMaxPending = sPending.size();
            firstOutputNs = firstSenderUs = relativeDriftUs = 0;
            Arrays.fill(sDecodeHistogram, 0);
        }
    }

    static boolean isIdr(byte[] bytes) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1
                    && (bytes[i + 3] & 31) == 5) return true;
        }
        return false;
    }

    public String diagnostics() {
        synchronized (lock) {
            String codec;
            try { codec = sDecoder == null ? "idle" : sDecoder.getName(); }
            catch (IllegalStateException unavailable) { codec = "restarting"; }
            return "Mode: " + (sLowLatency ? "Minimum delay" : "Audio/video sync")
                    + "\nSync wait: " + sLastHoldNs / 1_000_000 + " ms\nVideo: " + sVideoWidth + "×" + sVideoHeight + "\nDecoder: " + codec
                    + "\nFrames received: " + sFrameCount + "\nFrames decoded: " + sOutputFrames
                    + "\nWaiting for IDR: " + sAwaitingIdr + "\nDropped: " + sDroppedFrames
                    + "\nPending: " + sPending.size() + " (" + sPendingBytes / 1024 + " KiB)"
                    + "\nReceiver to decode p50 / p95: " + percentileLocked(50) + " / " + percentileLocked(95) + " ms"
                    + "\nOldest queued: " + oldestAgeLocked(clock.getAsLong()) / 1_000_000 + " ms"
                    + "\nAudioTrack estimate: " + AudioPlayer.getOutputLatencyMs() + " ms";
        }
    }

    /** On-demand adb diagnostics; no periodic log formatting or network telemetry. */
    public void dump(java.io.PrintWriter out) {
        synchronized (lock) {
            out.println("video_width=" + sVideoWidth);
            out.println("video_height=" + sVideoHeight);
            out.println("minimum_delay=" + sLowLatency);
            out.println("decoder_tuning=" + (sDecoder == null ? "idle" : sDecoder.tuning()));
            out.println("frames_received=" + sFrameCount);
            out.println("frames_decoded=" + sOutputFrames);
            out.println("frames_dropped=" + sDroppedFrames);
            out.println("pending_frames=" + sPending.size());
            out.println("pending_bytes=" + sPendingBytes);
            out.println("pending_frames_max=" + sMaxPending);
            out.println("codec_inflight=" + sSubmitted.size());
            out.println("timing_evictions=" + sTimingEvictions);
            out.println("awaiting_idr=" + sAwaitingIdr);
            out.println("sync_hold_ns=" + sLastHoldNs);
            out.println("queue_max_ns=" + sQueueMaxNs);
            out.println("receive_to_decode_count=" + sDecodeCount);
            out.println("receive_to_decode_mean_ns=" + (sDecodeCount == 0 ? 0 : sDecodeTotalNs / sDecodeCount));
            out.println("receive_to_decode_max_ns=" + sDecodeMaxNs);
            out.println("receive_to_decode_p50_ms=" + percentileLocked(50));
            out.println("receive_to_decode_p95_ms=" + percentileLocked(95));
            out.println("queue_oldest_ns=" + oldestAgeLocked(clock.getAsLong()));
            out.println("oversize_inputs=" + oversizeInputs);
            out.println("sender_to_decode_relative_drift_us=" + relativeDriftUs);
        }
    }

    private void feedCodecLocked() {
        VideoCodec decoder = sDecoder;
        if (decoder == null || sNeedsRestart) return;

        while (!sFreeInputs.isEmpty() && !sPending.isEmpty()) {
            Frame frame = sPending.peekFirst();
            long waitNs = holdTimeNsLocked(frame);
            if (waitNs > 0) {
                // Waiting here rather than at releaseOutputBuffer is deliberate: a timed release
                // pins an output buffer until its deadline, and there are only a handful of them,
                // so the decoder stalls and frames get dropped. Holding on the input side costs
                // nothing but a slot in a queue we already have.
                scheduleFeedLocked(waitNs);
                return;
            }
            sPending.pollFirst();
            sPendingBytes -= frame.data.length;
            lock.notifyAll();
            int index = sFreeInputs.pollFirst();
            try {
                ByteBuffer inputBuffer = decoder.getInputBuffer(index);
                if (inputBuffer == null || frame.data.length > inputBuffer.capacity()) {
                    oversizeInputs++;
                    sDroppedFrames += 1 + sPending.size();
                    sPending.clear();
                    sPendingBytes = 0;
                    sAwaitingIdr = sNeedsRestart = reconnect = true;
                    lock.notifyAll();
                    return;
                }
                inputBuffer.clear();
                inputBuffer.put(frame.data);
                // Keep MediaCodec timestamps on this device's monotonic clock. The sender's
                // clock is used only for lip sync; it must never schedule Surface presentation.
                long ptsUs = frame.senderUs == 0 ? 0 : Math.max(sLastCodecPtsUs + 1, frame.receivedNs / 1000);
                if (ptsUs > 0) {
                    sLastCodecPtsUs = ptsUs;
                    if (sSubmitted.size() >= 256) { sSubmitted.removeAt(0); sTimingEvictions++; }
                    sSubmitted.put(ptsUs, new Timing(frame));
                    sQueueMaxNs = Math.max(sQueueMaxNs, clock.getAsLong() - frame.receivedNs);
                }
                decoder.submit(index, frame.data.length, ptsUs);
            } catch (IllegalStateException e) {
                codecFailed(decoder);
                Log.w(TAG, "Codec rejected input buffer " + index, e);
                return;
            }
        }
    }

    /** How much longer this frame has to wait for the audio, 0 if it should go through now. */
    private long holdTimeNsLocked(Frame frame) {
        // The parameter sets belong to no instant in particular and must never be delayed
        sLastHoldNs = 0;
        if (sLowLatency || frame.senderUs <= 0) return 0;
        long dueNs = AvSync.localNanosForSenderUs(frame.senderUs);
        if (dueNs == AvSync.NO_TIME) return 0; // No audio to sync against yet
        long waitNs = dueNs - clock.getAsLong();
        if (waitNs <= 0) return 0;
        // A wait this long is not a lip sync correction, it is a bad reading. Show the frame.
        if (waitNs > MAX_HOLD_NS) return 0;
        sLastHoldNs = waitNs;
        return waitNs;
    }

    private void scheduleFeedLocked(long delayNs) {
        if (sDecoder == null || sFeedScheduled) return;
        sFeedScheduled = true;
        sDecoder.schedule(feed, Math.max(1L, delayNs / 1_000_000L));
    }

    /** Retries the hand-off once the frame at the head of the queue has become due. */
    private final Runnable feed = new Runnable() {
        @Override
        public void run() {
            synchronized (lock) {
                sFeedScheduled = false;
                feedCodecLocked();
            }
        }
    };

    void inputAvailable(VideoCodec codec, int index) {
        synchronized (lock) {
            if (codec != sDecoder || sNeedsRestart) return;
            sFreeInputs.addLast(index);
            feedCodecLocked();
        }
    }

    void outputAvailable(VideoCodec codec, int index, long ptsUs) {
        synchronized (lock) {
            if (codec != sDecoder || sNeedsRestart) return;
            sLastOutputNs = clock.getAsLong(); sOutputFrames++;
            Timing submitted = sSubmitted.get(ptsUs);
            if (submitted != null) {
                sSubmitted.remove(ptsUs);
                long latency = Math.max(0, sLastOutputNs - submitted.receivedNs);
                if (submitted.senderUs > 0) {
                    if (firstOutputNs == 0) {
                        firstOutputNs = sLastOutputNs;
                        firstSenderUs = submitted.senderUs;
                    }
                    relativeDriftUs = (sLastOutputNs - firstOutputNs) / 1000 - (submitted.senderUs - firstSenderUs);
                }
                sDecodeCount++; sDecodeTotalNs += latency;
                sDecodeMaxNs = Math.max(sDecodeMaxNs, latency);
                sDecodeHistogram[(int) Math.min(511, latency / 1_000_000)]++;
            }
            try {
                // Use local time for presentation. The audio hold already happened on input.
                codec.releaseOutput(index, sSurface != null, clock.getAsLong());
            } catch (IllegalStateException failure) {
                codecFailed(codec);
                Log.w(TAG, "Codec rejected output buffer " + index, failure);
            }
        }
    }

    void codecFailed(VideoCodec codec) {
        synchronized (lock) {
            if (codec != sDecoder || sNeedsRestart) return;
            // Never stop a decoder from its own callback thread. The reader rebuilds it.
            sDroppedFrames += sSubmitted.size();
            for (Frame pending : sPending) {
                if (pending.data != sSpsPps) sDroppedFrames++;
            }
            sNeedsRestart = true;
            sPending.clear();
            sPendingBytes = 0;
            sSubmitted.clear();
            sFreeInputs.clear();
            lock.notifyAll();
        }
    }
}
