package com.airplay.android;

import java.io.PrintWriter;

/** Audio lifecycle is independent of the video surface. One track per negotiated format. */
public final class AudioOutput {
    private static AudioPlayer player;
    private static int rate = 44100, channels = 2;
    private static float gain = 1, focusGain = 1;
    private static long failures, retryAfterNs;
    private static int consecutiveFailures;

    private AudioOutput() {}

    public static synchronized void format(int sampleRate, int channelCount) {
        flush();
        rate = sampleRate;
        channels = channelCount;
        AvSync.setAudioRate(rate);
        failures = consecutiveFailures = 0;
    }

    public static synchronized void volume(float value) {
        gain = value;
        if (player != null) player.setVolume(gain * focusGain);
    }

    static synchronized void focus(float value) {
        focusGain = value;
        volume(gain);
    }

    public static synchronized void write(byte[] pcm, long rtp) {
        if (retryAfterNs != 0 && System.nanoTime() < retryAfterNs) return;
        try {
            if (player == null) {
                player = new AudioPlayer(rate, channels);
                player.setVolume(gain * focusGain);
            }
            player.play(pcm, rtp);
            consecutiveFailures = 0;
        } catch (RuntimeException failure) {
            failed(failure);
        }
    }

    public static synchronized void idle() {
        if (player != null) {
            try { player.startShortSound(); }
            catch (RuntimeException failure) { failed(failure); }
        }
    }

    private static void failed(RuntimeException failure) {
        flush();
        if (++failures <= 3) android.util.Log.e("AudioOutput", "Audio output unavailable", failure);
        if (++consecutiveFailures >= 4) {
            throw new IllegalStateException("Audio output recovery exhausted", failure);
        }
        retryAfterNs = System.nanoTime() + (consecutiveFailures < 3 ? 250_000_000L : 5_000_000_000L);
    }

    public static synchronized void flush() {
        AudioPlayer old = player;
        player = null;
        retryAfterNs = 0;
        if (old != null) old.release();
        AvSync.reset();
    }

    public static synchronized void end() {
        flush();
        gain = 1;
    }

    public static synchronized void dump(PrintWriter out) {
        out.println("audio_player_present=" + (player != null));
        out.println("audio_output_failures=" + failures);
        out.println("audio_gain=" + gain);
        out.println("audio_focus_gain=" + focusGain);
        if (player != null) player.dump(out);
    }
}
