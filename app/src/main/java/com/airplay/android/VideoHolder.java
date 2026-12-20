package com.airplay.android;

import android.media.MediaCodec;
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

public class VideoHolder {
    private static final String TAG = "VideoHolder";

    /** Notified whenever the size of the decoded picture becomes known or changes. */
    public interface VideoSizeListener {
        void onVideoSizeChanged(int width, int height);
    }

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

    /** Guards the decoder lifecycle and the queues below. Never held across a blocking call. */
    private static final Object LOCK = new Object();
    /**
     * Serialises decoder rebuilds, which are triggered both by the surface callbacks and by the
     * receiving thread. Without it two rebuilds can overlap and leak a codec still holding the
     * surface. Held across stop()/release(), so it must never be taken while holding {@link #LOCK}.
     */
    private static final Object LIFECYCLE_LOCK = new Object();
    /**
     * Guards {@link #sAudioPlayer} only. Kept apart from {@link #LOCK} so that building an
     * AudioTrack, which takes a few milliseconds, cannot hold up a codec callback.
     */
    private static final Object AUDIO_LOCK = new Object();

    private static Surface sSurface;
    private static MediaCodec sDecoder;
    private static HandlerThread sCodecThread;
    /** Runs the codec callbacks and the delayed hand-off of frames that are not due yet. */
    private static Handler sCodecHandler;
    private static byte[] sSpsPps;
    private static boolean sConfigured;
    /** Set from the codec error callback; the receiving thread rebuilds on the next frame. */
    private static boolean sNeedsRestart;
    private static AudioPlayer sAudioPlayer;
    private static int audioRate = 44100, audioChannels = 2;
    public static void setAudioFormat(int rate, int channels) {
        releaseAudio();
        synchronized (AUDIO_LOCK) { audioRate = rate; audioChannels = channels; }
        AvSync.setAudioRate(rate);
    }
    /**
     * Linear gain the sender's volume slider last asked for, guarded by {@link #AUDIO_LOCK}. Kept
     * here rather than in the player because the track is built lazily on the first packet and
     * again for every session, while the volume can be set at any point either side of that.
     */
    private static float sAudioGain = 1f;

    /** Access units waiting for a codec input buffer, oldest first. */
    private static final ArrayDeque<Frame> sPending = new ArrayDeque<>();
    /** Input buffers the codec has handed out and that have nothing to carry yet. */
    private static final ArrayDeque<Integer> sFreeInputs = new ArrayDeque<>();

    /** True while a delayed {@link #FEED} is already queued, so only one is ever outstanding. */
    private static boolean sFeedScheduled;

    private static boolean sLowLatency = true;
    private static long sLastHoldNs;
    public static void setLowLatencyMode(boolean enabled) {
        synchronized (LOCK) {
            if (sLowLatency == enabled) return;
            sLowLatency = enabled;
            sLastHoldNs = 0;
            // Changing the presentation policy must preserve the H.264 reference chain.
            // Mac senders can use a long GOP: waiting for another IDR can freeze for minutes.
            if (sCodecHandler != null) {
                sCodecHandler.removeCallbacks(FEED);
                sFeedScheduled = false;
            }
            feedCodecLocked();
        }
    }

    private static long sLastOutputNs;
    private static boolean sAwaitingIdr = true;
    private static long sFrameCount;
    private static long sDroppedFrames;
    private static long sOutputFrames;
    private static long sPendingBytes;
    private static int sMaxPending;
    private static long sLastCodecPtsUs;
    private static long sDecodeCount, sDecodeTotalNs, sDecodeMaxNs, sQueueMaxNs, sTimingEvictions;
    private static final long[] sDecodeHistogram = new long[512];
    private static final LongSparseArray<Frame> sSubmitted = new LongSparseArray<>();

    private static volatile VideoSizeListener sSizeListener;
    // Size announced by the sender in the mirroring header (hint used to configure the decoder)
    private static int sHeaderWidth;
    private static int sHeaderHeight;
    // Size actually reported by the decoder, this is what the surface must match
    private static int sVideoWidth;
    private static int sVideoHeight;

    private static final class Frame {
        final byte[] data;
        /** Sender NTP time this picture was captured at, or 0 for the parameter sets. */
        final long senderUs;
        final long receivedNs;
        Frame(byte[] data, long senderUs) { this(data, senderUs, System.nanoTime()); }
        Frame(byte[] data, long senderUs, long receivedNs) {
            this.data = data;
            this.senderUs = senderUs;
            this.receivedNs = receivedNs;
        }
    }

    public static void setVideoSizeListener(VideoSizeListener listener) {
        int width;
        int height;
        synchronized (LOCK) {
            sSizeListener = listener;
            width = sVideoWidth;
            height = sVideoHeight;
        }
        if (listener != null && width > 0 && height > 0) {
            listener.onVideoSizeChanged(width, height);
        }
    }

    /**
     * Reports that the sender has torn the mirroring session down, so the UI can go back to its
     * idle state. The decoder is deliberately left alone: it is reconfigured from the next
     * session's SPS/PPS anyway, and tearing it down here would race with the receiving threads.
     *
     * <p>Whether a session is running is asked of the announced size rather than the decoder's,
     * because the two come apart precisely when the decoder is reused. A second session at the
     * same resolution keeps the codec it already has, so nothing reports an output format and the
     * decoder's geometry stays at zero; a guard reading that would decide there was nothing to end
     * and leave the last frame of the session on screen for good. Both are cleared, so that the
     * next session's announcement is seen as new however closely it resembles this one.
     */
    public static void notifySessionEnded() {
        synchronized (LIFECYCLE_LOCK) {
            MediaCodec decoder;
            HandlerThread thread;
            synchronized (LOCK) {
                decoder = sDecoder;
                thread = sCodecThread;
                sDecoder = null;
                sCodecThread = null;
                resetDecodeStateLocked();
                sCodecHandler = null;
                sSpsPps = null;
                sFrameCount = sDroppedFrames = sOutputFrames = 0;
                sDecodeCount = sDecodeTotalNs = sDecodeMaxNs = sQueueMaxNs = sTimingEvictions = 0;
                sMaxPending = 0;
                Arrays.fill(sDecodeHistogram, 0);
            }
            disposeDecoder(decoder, thread);
        }
        AvSync.reset();
        synchronized (LOCK) {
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

    public static void setSurface(Surface surface) {
        byte[] spsPps;
        synchronized (LOCK) {
            if (surface == sSurface) return; // Avoid re-initializing with same surface
            sSurface = surface;
            spsPps = sSpsPps;
        }
        // A brand new surface needs the stream parameters again before it can decode
        startDecoder(spsPps);
    }

    /**
     * Applies the volume the sender asked for, and remembers it for the track that is built for
     * the next session.
     *
     * @param gain 0 for silence, 1 for the samples as they arrive
     */
    public static void setAudioVolume(float gain) {
        AudioPlayer player;
        synchronized (AUDIO_LOCK) {
            sAudioGain = gain;
            player = sAudioPlayer;
        }
        if (player != null) {
            player.setVolume(gain);
        }
    }

    /**
     * Lets go of the audio track at the end of a session.
     *
     * <p>Not merely tidiness. The track keeps around a tenth of a second of samples it accepted but
     * never presented, and its playback head stops where the sound stopped. Carried into the next
     * session that residue is the first thing heard, and worse, the ceiling reads the leftover as a
     * queue already too deep and refuses packets until its escape hatch gives way, which is heard as
     * a second or so of mangled audio on connecting. A new track starts the next session on the path
     * that fills the buffer deliberately before playing.
     */
    public static void releaseAudio() {
        AudioPlayer player;
        synchronized (AUDIO_LOCK) {
            player = sAudioPlayer;
            sAudioPlayer = null;
            // Back to full scale as well: the next sender states its volume when it connects,
            // but one that never does must not inherit a slider left at the bottom by the last
            sAudioGain = 1f;
        }
        if (player != null) {
            player.release();
        }
    }

    public static void release() {
        releaseAudio();
        releaseSurface();
    }

    /** The service owns audio; closing the UI only releases its video surface and decoder. */
    public static void releaseSurface() {
        MediaCodec decoder;
        HandlerThread thread;
        synchronized (LIFECYCLE_LOCK) {
            synchronized (LOCK) {
                decoder = sDecoder;
                thread = sCodecThread;
                sDecoder = null;
                sCodecThread = null;
                sCodecHandler = null;
                sSurface = null;
                // Cleared alongside the decoder's own geometry, so that whatever the next sender
                // announces counts as a change even if it happens to match what this one used
                sHeaderWidth = 0;
                sHeaderHeight = 0;
                sVideoWidth = 0;
                sVideoHeight = 0;
                resetDecodeStateLocked();
            }
            // Outside LOCK: release() waits for the callback thread, which needs LOCK itself
            disposeDecoder(decoder, thread);
        }
    }

    private static void resetDecodeStateLocked() {
        sConfigured = false;
        sAwaitingIdr = true;
        sLastOutputNs = System.nanoTime();
        sNeedsRestart = false;
        sPending.clear();
        sPendingBytes = 0;
        sSubmitted.clear();
        sFreeInputs.clear();
        if (sCodecHandler != null) {
            sCodecHandler.removeCallbacks(FEED);
        }
        sFeedScheduled = false;
        LOCK.notifyAll();
    }

    private static void disposeDecoder(MediaCodec decoder, HandlerThread thread) {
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
    private static void startDecoder(byte[] spsPps) {
        synchronized (LIFECYCLE_LOCK) {
            MediaCodec oldDecoder;
            HandlerThread oldThread;
            Surface surface;
            int width;
            int height;
            synchronized (LOCK) {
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

            if (surface == null || spsPps == null) return;

            MediaCodec decoder = null;
            HandlerThread thread = null;
            Handler handler = null;
            try {
                thread = new HandlerThread("VideoDecoder", android.os.Process.THREAD_PRIORITY_DISPLAY);
                thread.start();
                handler = new Handler(thread.getLooper());

                decoder = configureDecoder(width, height, surface, handler, true);
                synchronized (LOCK) {
                    sDecoder = decoder;
                    decoder.start();
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to start decoder", e);
                synchronized (LOCK) {
                    if (sDecoder == decoder) sDecoder = null;
                    resetDecodeStateLocked();
                    sCodecHandler = null;
                }
                disposeDecoder(decoder, thread);
                return;
            }

            synchronized (LOCK) {
                sDecoder = decoder;
                sCodecThread = thread;
                sCodecHandler = handler;
                sConfigured = true;
                // The parameter sets are handed over in-band as the first access unit instead of
                // through csd-0/csd-1: the sender repeats them whenever the geometry changes, and
                // hardware decoders that drive a TV video plane only pick them up from the
                // bitstream itself.
                sPending.addLast(new Frame(spsPps, 0));
                sPendingBytes += spsPps.length;
                feedCodecLocked();
            }
            Log.i(TAG, "Decoder started at " + width + "x" + height);
        }
    }

    private static String sDecoderTuning = "standard";

    private static MediaCodec configureDecoder(int width, int height, Surface surface,
                                               Handler handler, boolean tryVendor) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        boolean vendor = tryVendor && "Amazon".equalsIgnoreCase(Build.MANUFACTURER)
                && codec.getName().toLowerCase(java.util.Locale.ROOT).startsWith("omx.mtk.");
        try {
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            // Fire OS's MediaTek ACodec supports this before Android 11's standard key.
            // Scope it to the tested vendor; older non-Amazon TVs can hang with this option.
            if (vendor) format.setInteger("vdec-lowlatency", 1);
            codec.setCallback(CALLBACK, handler);
            codec.configure(format, surface, null, 0);
            codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            sDecoderTuning = vendor ? "amazon-mtk-low-latency" : "standard";
            return codec;
        } catch (Exception failure) {
            try { codec.release(); } catch (Exception ignored) { }
            if (!vendor) throw failure;
            Log.w(TAG, "Vendor decoder tuning rejected, using standard configuration", failure);
            return configureDecoder(width, height, surface, handler, false);
        }
    }

    /** Size announced by the sender in the mirroring header, used as a configuration hint. */
    public static void onVideoFormat(int width, int height) {
        if (width <= 0 || height <= 0) return;
        boolean announceSize;
        synchronized (LOCK) {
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

    public static void onSpsPpsData(byte[] spsPps) {
        synchronized (LOCK) {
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

    private static void notifyVideoSize(int width, int height) {
        VideoSizeListener listener = sSizeListener;
        if (listener != null) {
            listener.onVideoSizeChanged(width, height);
        }
    }

    /**
     * Reads the real picture size from the decoder output format, honouring the crop
     * rectangle when the codec pads the frame up to a macroblock multiple.
     */
    private static void updateVideoSizeFromOutputFormat(MediaFormat format) {
        int width = format.containsKey(MediaFormat.KEY_WIDTH) ? format.getInteger(MediaFormat.KEY_WIDTH) : 0;
        int height = format.containsKey(MediaFormat.KEY_HEIGHT) ? format.getInteger(MediaFormat.KEY_HEIGHT) : 0;
        if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
            width = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
        }
        if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
            height = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
        }
        if (width <= 0 || height <= 0) return;

        synchronized (LOCK) {
            if (width == sVideoWidth && height == sVideoHeight) return;
            sVideoWidth = width;
            sVideoHeight = height;
        }
        Log.i(TAG, "Decoder output size " + width + "x" + height);
        notifyVideoSize(width, height);
    }

    /** @param senderUs time on the sender's NTP clock at which this picture was captured */
    public static void onVideoData(byte[] video, long senderUs) {
        long receivedNs = System.nanoTime();
        byte[] spsPps = null;
        synchronized (LOCK) {
            if (sConfigured && !sPending.isEmpty() && System.nanoTime() - sLastOutputNs > 3_000_000_000L) {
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
                // instead, releasing LOCK so codec callbacks can drain it while the reader waits.
                MediaCodec decoder = sDecoder;
                while (sConfigured && sDecoder == decoder
                        && (sPending.size() >= MAX_PENDING_FRAMES
                        || pendingBytesLocked() + video.length > 8 * 1024 * 1024)) {
                    try { LOCK.wait(20); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (System.nanoTime() - sLastOutputNs > 3_000_000_000L) {
                        sNeedsRestart = true;
                        break;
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
                if (sFrameCount % 300 == 0) {
                    Log.i(TAG, "Frame #" + sFrameCount + ": pending=" + sPending.size()
                            + ", dropped=" + sDroppedFrames + ", size=" + video.length);
                }
                return;
            }
        }
        // Recovering from a codec fault: rebuild outside the lock, the frame itself is skipped
        // because decoding can only pick up again at the next IDR anyway
        Log.w(TAG, "Restarting decoder after codec error");
        startDecoder(spsPps);
    }

    /**
     * Pairs the access units that arrived with the input buffers the codec handed out, holding a
     * frame back until the sound recorded with it is about to be heard.
     */
    static boolean isIdr(byte[] bytes) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1
                    && (bytes[i + 3] & 31) == 5) return true;
        }
        return false;
    }

    public static String diagnostics() {
        synchronized (LOCK) {
            String codec;
            try { codec = sDecoder == null ? "idle" : sDecoder.getName(); }
            catch (IllegalStateException unavailable) { codec = "restarting"; }
            return "Mode: " + (sLowLatency ? "Minimum delay" : "Audio/video sync")
                    + "\nSync wait: " + sLastHoldNs / 1_000_000 + " ms\nVideo: " + sVideoWidth + "×" + sVideoHeight + "\nDecoder: " + codec
                    + "\nFrames received: " + sFrameCount + "\nFrames decoded: " + sOutputFrames
                    + "\nWaiting for IDR: " + sAwaitingIdr + "\nDropped: " + sDroppedFrames
                    + "\nPending: " + sPending.size() + " (" + pendingBytesLocked() / 1024 + " KiB)"
                    + "\nAudio output latency: " + AudioPlayer.getOutputLatencyMs() + " ms";
        }
    }

    /** On-demand adb diagnostics; no periodic log formatting or network telemetry. */
    public static void dump(java.io.PrintWriter out) {
        synchronized (LOCK) {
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
            long target = (sDecodeCount * 95 + 99) / 100, cumulative = 0;
            int p95 = 0;
            for (; p95 < sDecodeHistogram.length - 1; p95++) {
                cumulative += sDecodeHistogram[p95];
                if (cumulative >= target) break;
            }
            out.println("receive_to_decode_p95_ms=" + p95);
        }
    }

    public static void dumpAudio(java.io.PrintWriter out) {
        AudioPlayer player;
        synchronized (AUDIO_LOCK) { player = sAudioPlayer; }
        out.println("audio_player_present=" + (player != null));
        if (player != null) player.dump(out);
    }

    private static long pendingBytesLocked() {
        return sPendingBytes;
    }

    private static void feedCodecLocked() {
        MediaCodec decoder = sDecoder;
        if (decoder == null) return;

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
            LOCK.notifyAll();
            int index = sFreeInputs.pollFirst();
            try {
                ByteBuffer inputBuffer = decoder.getInputBuffer(index);
                if (inputBuffer == null) continue;
                if (frame.data.length > inputBuffer.capacity()) {
                    Log.w(TAG, "Access unit of " + frame.data.length + " bytes exceeds the input"
                            + " buffer (" + inputBuffer.capacity() + "), dropping it");
                    sFreeInputs.addFirst(index);
                    continue;
                }
                inputBuffer.clear();
                inputBuffer.put(frame.data);
                // Keep MediaCodec timestamps on this device's monotonic clock. The sender's
                // clock is used only for lip sync; it must never schedule Surface presentation.
                long ptsUs = frame.senderUs == 0 ? 0 : Math.max(sLastCodecPtsUs + 1, frame.receivedNs / 1000);
                if (ptsUs > 0) {
                    sLastCodecPtsUs = ptsUs;
                    if (sSubmitted.size() >= 256) { sSubmitted.removeAt(0); sTimingEvictions++; }
                    sSubmitted.put(ptsUs, frame);
                    sQueueMaxNs = Math.max(sQueueMaxNs, System.nanoTime() - frame.receivedNs);
                }
                try { decoder.queueInputBuffer(index, 0, frame.data.length, ptsUs, 0); }
                catch (IllegalStateException failure) { sSubmitted.remove(ptsUs); sNeedsRestart = true; throw failure; }
            } catch (IllegalStateException e) {
                Log.w(TAG, "Codec rejected input buffer " + index, e);
                return;
            }
        }
    }

    /** How much longer this frame has to wait for the audio, 0 if it should go through now. */
    private static long holdTimeNsLocked(Frame frame) {
        // The parameter sets belong to no instant in particular and must never be delayed
        if (sLowLatency || frame.senderUs <= 0) { sLastHoldNs = 0; return 0; }
        long dueNs = AvSync.localNanosForSenderUs(frame.senderUs);
        if (dueNs == AvSync.NO_TIME) return 0; // No audio to sync against yet
        long waitNs = dueNs - System.nanoTime();
        if (waitNs <= 0) return 0;
        // A wait this long is not a lip sync correction, it is a bad reading. Show the frame.
        if (waitNs > MAX_HOLD_NS) return 0;
        sLastHoldNs = waitNs;
        return waitNs;
    }

    private static void scheduleFeedLocked(long delayNs) {
        Handler handler = sCodecHandler;
        if (handler == null || sFeedScheduled) return;
        sFeedScheduled = true;
        handler.postDelayed(FEED, Math.max(1L, delayNs / 1_000_000L));
    }

    /** Retries the hand-off once the frame at the head of the queue has become due. */
    private static final Runnable FEED = new Runnable() {
        @Override
        public void run() {
            synchronized (LOCK) {
                sFeedScheduled = false;
                feedCodecLocked();
            }
        }
    };

    private static final MediaCodec.Callback CALLBACK = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec codec, int index) {
            synchronized (LOCK) {
                if (codec != sDecoder) return;
                sFreeInputs.addLast(index);
                feedCodecLocked();
            }
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            synchronized (LOCK) {
                if (codec != sDecoder) return;
                sLastOutputNs = System.nanoTime(); sOutputFrames++;
                Frame submitted = sSubmitted.get(info.presentationTimeUs);
                if (submitted != null) {
                    sSubmitted.remove(info.presentationTimeUs);
                    long latency = Math.max(0, sLastOutputNs - submitted.receivedNs);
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
                codec.releaseOutputBuffer(index, System.nanoTime());
            } catch (IllegalStateException e) {
                Log.w(TAG, "Codec rejected output buffer " + index, e);
            }
        }

        @Override
        public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            synchronized (LOCK) {
                // A decoder that is on its way out may still report the geometry of the previous
                // session, which would put a stale size back on the surface
                if (codec != sDecoder) return;
            }
            Log.i(TAG, "Output format changed: " + format);
            updateVideoSizeFromOutputFormat(format);
        }

        @Override
        public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            Log.e(TAG, "Decoder error, recoverable=" + e.isRecoverable(), e);
            synchronized (LOCK) {
                if (codec != sDecoder) return;
                // Rebuilding here would deadlock against this very callback thread, so only
                // flag it and let the receiving thread do the work on the next frame
                sNeedsRestart = true;
                sPending.clear();
                sPendingBytes = 0;
                sSubmitted.clear();
                sFreeInputs.clear();
                LOCK.notifyAll();
            }
        }
    };

    public static void onAudioData(byte[] audio, long rtpTime) {
        AudioPlayer player;
        synchronized (AUDIO_LOCK) {
            if (sAudioPlayer == null) {
                sAudioPlayer = new AudioPlayer(audioRate, audioChannels);
                sAudioPlayer.setVolume(sAudioGain);
            }
            player = sAudioPlayer;
        }
        player.play(audio, rtpTime);
    }
}
