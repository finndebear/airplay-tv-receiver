package com.airplay.android;

import android.view.Surface;
import java.io.PrintWriter;

/** The activity owns the surface and user preferences. The stream owns its decoder. */
public final class VideoHolder {
    private VideoHolder() {}

    public interface VideoSizeListener {
        void onVideoSizeChanged(int width, int height);
    }

    private static volatile VideoDecoderSession session = new VideoDecoderSession(System::nanoTime);
    private static Surface surface;
    private static VideoSizeListener listener;
    private static boolean lowLatency = true;

    public static synchronized void notifySessionEnded() {
        session.close();
        VideoDecoderSession next = new VideoDecoderSession(System::nanoTime);
        next.setLowLatencyMode(lowLatency);
        next.setVideoSizeListener(listener);
        next.setSurface(surface);
        session = next;
    }

    static synchronized void setSurface(Surface value) {
        surface = value;
        session.setSurface(value);
    }

    static synchronized void releaseSurface(Surface previous) {
        if (surface == previous) setSurface(null);
    }

    static synchronized void setVideoSizeListener(VideoSizeListener value) {
        listener = value;
        session.setVideoSizeListener(value);
    }

    static synchronized void clearVideoSizeListener(VideoSizeListener previous) {
        if (listener == previous) setVideoSizeListener(null);
    }

    static synchronized void setLowLatencyMode(boolean enabled) {
        lowLatency = enabled;
        session.setLowLatencyMode(enabled);
    }

    static void onVideoFormat(int width, int height) { session.onVideoFormat(width, height); }
    static void onVideoData(byte[] data, long senderUs) { session.onVideoData(data, senderUs); }
    static void onSpsPpsData(byte[] data) { session.onSpsPpsData(data); }
    static void resetMeasurements() { session.resetMeasurements(); }
    static String diagnostics() { return session.diagnostics(); }
    static void dump(PrintWriter out) { session.dump(out); }
}
