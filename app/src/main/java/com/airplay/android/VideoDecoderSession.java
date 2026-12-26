package com.airplay.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.graphics.SurfaceTexture;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.LongSparseArray;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** All decoder state and callbacks are confined to one mirroring session. */
final class VideoDecoderSession {
    private static final String TAG = "VideoDecoder";
    private final java.util.function.LongSupplier clock;
    private boolean closed;

    VideoDecoderSession(java.util.function.LongSupplier clock) { this.clock = clock; }

    private static final int DEFAULT_WIDTH = 1920;
    private static final int DEFAULT_HEIGHT = 1080;
    /** Upper bound for one access unit, matching the payload limit of the mirroring receiver. */
    private static final int MAX_INPUT_SIZE = 2 * 1024 * 1024;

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
    // Keep decoding offscreen across HOME/standby. Frames are released without rendering.
    private SurfaceTexture parkingTexture;
    private Surface parkingSurface;
    private Surface parkingSurface() {
        if (parkingSurface == null) {
            parkingTexture = new SurfaceTexture(false);
            parkingTexture.setDefaultBufferSize(DEFAULT_WIDTH, DEFAULT_HEIGHT);
            parkingSurface = new Surface(parkingTexture);
        }
        return parkingSurface;
    }

    private MediaCodec sDecoder;
    private HandlerThread sCodecThread;
    /** Runs the codec callbacks and the delayed hand-off of frames that are not due yet. */
    private Handler sCodecHandler;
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
            if (sCodecHandler != null) {
                sCodecHandler.removeCallbacks(feed);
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

    static final class Frame {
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
            MediaCodec decoder;
            HandlerThread thread;
            synchronized (lock) {
                closed = true;
                decoder = sDecoder;
                thread = sCodecThread;
                sDecoder = null;
                sCodecThread = null;
                resetDecodeStateLocked();
                sCodecHandler = null;
                sSpsPps = null;
            }
            disposeDecoder(decoder, thread);
            if (parkingSurface != null) {
                parkingSurface.release();
                parkingTexture.release();
                parkingSurface = null;
                parkingTexture = null;
            }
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
            byte[] params;
            synchronized (lock) {
                if (closed || surface == sSurface) return;
                sSurface = surface;
                params = sSpsPps;
                if (sDecoder != null && !sNeedsRestart) {
                    try {
                        sDecoder.setOutputSurface(surface != null ? surface : parkingSurface());
                        if (surface != null) notifyVideoSize(sVideoWidth > 0 ? sVideoWidth : sHeaderWidth,
                                sVideoHeight > 0 ? sVideoHeight : sHeaderHeight);
                        return;
                    } catch (RuntimeException incompatible) {
                        Log.w(TAG, "Cannot switch decoder surface", incompatible);
                        reconnect = true;
                    }
                }
            }
            if (params != null) startDecoder(params);
        }
    }

    private void resetDecodeStateLocked() {
        sConfigured = false;
        sAwaitingIdr = true;
        sLastOutputNs = clock.getAsLong();
        sNeedsRestart = false;
        sPending.clear();
        sPendingBytes = 0;
        sSubmitted.clear();
        sFreeInputs.clear();
        if (sCodecHandler != null) {
            sCodecHandler.removeCallbacks(feed);
        }
        sFeedScheduled = false;
        lock.notifyAll();
    }

    private void disposeDecoder(MediaCodec decoder, HandlerThread thread) {
        if (decoder != null) {
            try { decoder.stop(); } catch (Exception e) { /* ignore */ }
            try { decoder.release(); } catch (Exception e) { /* ignore */ }
        }
        if (thread != null) {
            thread.quitSafely();
        }
    }

    /**
     * Builds a decoder driven by callbacks instead of by polling. The receiving thread then only
     * ever appends to {@link #sPending}, so a slow codec can no longer stall the socket reads.
     */
    private void startDecoder(byte[] spsPps) {
        synchronized (lifecycleLock) {
            MediaCodec oldDecoder;
            HandlerThread oldThread;
            Surface surface;
            int width;
            int height;
            synchronized (lock) {
                if (closed) return;
                oldDecoder = sDecoder;
                oldThread = sCodecThread;
                sDecoder = null;
                sCodecThread = null;
                resetDecodeStateLocked();
                surface = sSurface;
                width = sHeaderWidth > 0 ? sHeaderWidth : DEFAULT_WIDTH;
                height = sHeaderHeight > 0 ? sHeaderHeight : DEFAULT_HEIGHT;
            }
            disposeDecoder(oldDecoder, oldThread);

            if (spsPps == null) return;

            MediaCodec decoder = null;
            HandlerThread thread = null;
            Handler handler = null;
            try {
                thread = new HandlerThread("VideoDecoder", android.os.Process.THREAD_PRIORITY_DISPLAY);
                thread.start();
                handler = new Handler(thread.getLooper());

                decoder = configureDecoder(width, height, surface != null ? surface : parkingSurface(), handler, true);
                synchronized (lock) {
                    sDecoder = decoder;
                    decoder.start();
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to start decoder", e);
                synchronized (lock) {
                    if (sDecoder == decoder) sDecoder = null;
                    resetDecodeStateLocked();
                    sCodecHandler = null;
                }
                disposeDecoder(decoder, thread);
                return;
            }

            synchronized (lock) {
                sDecoder = decoder;
                sCodecThread = thread;
                sCodecHandler = handler;
                sConfigured = true;
                // The parameter sets are handed over in-band as the first access unit instead of
                // through csd-0/csd-1: the sender repeats them whenever the geometry changes, and
                // hardware decoders that drive a TV video plane only pick them up from the
                // bitstream itself.
                sPending.addLast(new Frame(spsPps, 0, clock.getAsLong()));
                sPendingBytes += spsPps.length;
                feedCodecLocked();
            }
            Log.i(TAG, "Decoder started at " + width + "x" + height);
        }
    }

    private volatile String sDecoderTuning = "standard";

    private String preferredCodec(int width, int height) {
        if (Build.VERSION.SDK_INT < 29) return null;
        String best = null;
        int score = -1;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated()) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType("video/avc");
                if (!caps.getVideoCapabilities().isSizeSupported(width, height)) continue;
                int quality = caps.getVideoCapabilities().areSizeAndRateSupported(width, height, 60) ? 2 : 0;
                if (Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(
                        MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) quality++;
                if (quality > score) { best = info.getName(); score = quality; }
            } catch (IllegalArgumentException unsupported) { /* not AVC */ }
        }
        return best;
    }

    private MediaCodec configureDecoder(int width, int height, Surface surface,
                                               Handler handler, boolean tryVendor) throws Exception {
        String preferred = tryVendor ? preferredCodec(width, height) : null;
        MediaCodec codec;
        try {
            codec = preferred == null ? MediaCodec.createDecoderByType("video/avc")
                    : MediaCodec.createByCodecName(preferred);
        } catch (Exception failure) {
            if (preferred == null) throw failure;
            return configureDecoder(width, height, surface, handler, false);
        }
        boolean vendor = tryVendor && "Amazon".equalsIgnoreCase(Build.MANUFACTURER)
                && codec.getName().toLowerCase(java.util.Locale.ROOT).startsWith("omx.mtk.");
        try {
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
            if (tryVendor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            // Fire OS's MediaTek ACodec supports this before Android 11's standard key.
            // Scope it to the tested vendor; older non-Amazon TVs can hang with this option.
            if (vendor) format.setInteger("vdec-lowlatency", 1);
            codec.setCallback(callback, handler);
            codec.configure(format, surface, null, 0);
            codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            sDecoderTuning = vendor ? "amazon-mtk-low-latency" : "standard";
            return codec;
        } catch (Exception failure) {
            try { codec.release(); } catch (Exception ignored) { }
            if (!tryVendor) throw failure;
            Log.w(TAG, "Vendor decoder tuning rejected, using standard configuration", failure);
            return configureDecoder(width, height, surface, handler, false);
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

    /**
     * Reads the real picture size from the decoder output format, honouring the crop
     * rectangle when the codec pads the frame up to a macroblock multiple.
     */
    private void updateVideoSizeFromOutputFormat(MediaCodec source, MediaFormat format) {
        int width = format.containsKey(MediaFormat.KEY_WIDTH) ? format.getInteger(MediaFormat.KEY_WIDTH) : 0;
        int height = format.containsKey(MediaFormat.KEY_HEIGHT) ? format.getInteger(MediaFormat.KEY_HEIGHT) : 0;
        if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
            width = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
        }
        if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
            height = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
        }
        if (width <= 0 || height <= 0) return;

        synchronized (lock) {
            if (source != sDecoder || (width == sVideoWidth && height == sVideoHeight)) return;
            sVideoWidth = width;
            sVideoHeight = height;
            notifyVideoSize(width, height);
        }
    }

    /** @param senderUs time on the sender's NTP clock at which this picture was captured */
    public void onVideoData(byte[] video, long senderUs) {
        long receivedNs = clock.getAsLong();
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
                MediaCodec decoder = sDecoder;
                while (sConfigured && sDecoder == decoder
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
        startDecoder(spsPps);
        if (!isIdr(video)) throw new IllegalStateException("Decoder recovery needs a key frame");
        synchronized (lock) {
            if (!sConfigured || sNeedsRestart) throw new IllegalStateException("Decoder unavailable");
        }
        onVideoData(video, senderUs);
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
            out.println("decoder_tuning=" + sDecoderTuning);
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
        MediaCodec decoder = sDecoder;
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
                try { decoder.queueInputBuffer(index, 0, frame.data.length, ptsUs, 0); }
                catch (IllegalStateException failure) { sSubmitted.remove(ptsUs); sNeedsRestart = true; throw failure; }
            } catch (IllegalStateException e) {
                sNeedsRestart = true;
                Log.w(TAG, "Codec rejected input buffer " + index, e);
                return;
            }
        }
    }

    /** How much longer this frame has to wait for the audio, 0 if it should go through now. */
    long holdTimeNsLocked(Frame frame) {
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
        Handler handler = sCodecHandler;
        if (handler == null || sFeedScheduled) return;
        sFeedScheduled = true;
        handler.postDelayed(feed, Math.max(1L, delayNs / 1_000_000L));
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

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec codec, int index) {
            synchronized (lock) {
                if (codec != sDecoder) return;
                sFreeInputs.addLast(index);
                feedCodecLocked();
            }
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            synchronized (lock) {
                if (codec != sDecoder) return;
                sLastOutputNs = clock.getAsLong(); sOutputFrames++;
                Timing submitted = sSubmitted.get(info.presentationTimeUs);
                if (submitted != null) {
                    sSubmitted.remove(info.presentationTimeUs);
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
            }
            // Straight to the screen: the wait for the audio already happened before this frame
            // was handed to the decoder, so there is nothing left to time here.
            try {
                // Explicit local time avoids the remote PTS and bypasses any audio hold here.
                // SurfaceView can replace older decoded pictures in the same VSYNC safely.
                synchronized (lock) {
                    if (codec != sDecoder) return;
                    if (sSurface == null) codec.releaseOutputBuffer(index, false);
                    else codec.releaseOutputBuffer(index, clock.getAsLong());
                }
            } catch (IllegalStateException e) {
                Log.w(TAG, "Codec rejected output buffer " + index, e);
            }
        }

        @Override
        public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            synchronized (lock) {
                // A decoder that is on its way out may still report the geometry of the previous
                // session, which would put a stale size back on the surface
                if (codec != sDecoder) return;
            }
            Log.i(TAG, "Output format changed: " + format);
            updateVideoSizeFromOutputFormat(codec, format);
        }

        @Override
        public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            Log.e(TAG, "Decoder error, recoverable=" + e.isRecoverable(), e);
            synchronized (lock) {
                if (codec != sDecoder) return;
                // Rebuilding here would deadlock against this very callback thread, so only
                // flag it and let the receiving thread do the work on the next frame
                sNeedsRestart = true;
                sPending.clear();
                sPendingBytes = 0;
                sSubmitted.clear();
                sFreeInputs.clear();
                lock.notifyAll();
            }
        }
    };

}
