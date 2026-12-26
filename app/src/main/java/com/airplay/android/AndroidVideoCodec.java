package com.airplay.android;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;

/** Owns the platform codec, its callback thread and optional offscreen surface. */
final class AndroidVideoCodec extends MediaCodec.Callback implements VideoCodec {
    private static final String TAG = "VideoDecoder";
    private static final int MAX_INPUT_SIZE = 2 * 1024 * 1024;
    private final HandlerThread thread = new HandlerThread(TAG, android.os.Process.THREAD_PRIORITY_DISPLAY);
    private final VideoDecoderSession session;
    private final Handler handler;
    private final MediaCodec codec;
    private String tuning = "standard";
    private SurfaceTexture texture;
    private Surface parking;

    AndroidVideoCodec(VideoDecoderSession session, int width, int height, Surface surface) throws Exception {
        this.session = session;
        thread.start();
        try {
            handler = new Handler(thread.getLooper());
            codec = configureDecoder(width, height, output(surface), handler, true);
        } catch (Exception failure) {
            releaseResources();
            throw failure;
        }
    }

    private Surface output(Surface surface) {
        if (surface != null) return surface;
        if (parking == null) {
            texture = new SurfaceTexture(false);
            texture.setDefaultBufferSize(1920, 1080);
            parking = new Surface(texture);
        }
        return parking;
    }

    @Override public void start() { codec.start(); }
    @Override public String getName() { return codec.getName(); }
    @Override public String tuning() { return tuning; }
    @Override public void setOutputSurface(Surface surface) { codec.setOutputSurface(output(surface)); }
    @Override public ByteBuffer getInputBuffer(int index) { return codec.getInputBuffer(index); }
    @Override public void submit(int index, int bytes, long ptsUs) {
        codec.queueInputBuffer(index, 0, bytes, ptsUs, 0);
    }
    @Override public void releaseOutput(int index, boolean render, long nowNs) {
        if (render) codec.releaseOutputBuffer(index, nowNs);
        else codec.releaseOutputBuffer(index, false);
    }
    @Override public void schedule(Runnable work, long delayMs) { handler.postDelayed(work, delayMs); }
    @Override public void cancel(Runnable work) { handler.removeCallbacks(work); }

    @Override public void close() {
        try { codec.stop(); } catch (RuntimeException ignored) { }
        try { codec.release(); } catch (RuntimeException ignored) { }
        releaseResources();
    }

    private void releaseResources() {
        thread.quitSafely();
        if (parking != null) parking.release();
        if (texture != null) texture.release();
    }

    @Override public void onInputBufferAvailable(MediaCodec source, int index) {
        if (source == codec) session.inputAvailable(this, index);
    }
    @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
        if (source == codec) session.outputAvailable(this, index, info.presentationTimeUs);
    }
    @Override public void onError(MediaCodec source, MediaCodec.CodecException failure) {
        if (source != codec) return;
        Log.e(TAG, "Decoder error, recoverable=" + failure.isRecoverable(), failure);
        session.codecFailed(this);
    }

    @Override public void onOutputFormatChanged(MediaCodec source, MediaFormat format) {
        if (source != codec) return;
        int width = format.containsKey(MediaFormat.KEY_WIDTH) ? format.getInteger(MediaFormat.KEY_WIDTH) : 0;
        int height = format.containsKey(MediaFormat.KEY_HEIGHT) ? format.getInteger(MediaFormat.KEY_HEIGHT) : 0;
        if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
            width = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
        }
        if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
            height = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
        }
        if (width <= 0 || height <= 0) return;

        session.outputSize(this, width, height);
    }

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
            codec.setCallback(this, handler);
            codec.configure(format, surface, null, 0);
            codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            tuning = vendor ? "amazon-mtk-low-latency" : "standard";
            return codec;
        } catch (Exception failure) {
            try { codec.release(); } catch (Exception ignored) { }
            if (!tryVendor) throw failure;
            Log.w(TAG, "Vendor decoder tuning rejected, using standard configuration", failure);
            return configureDecoder(width, height, surface, handler, false);
        }
    }
}
