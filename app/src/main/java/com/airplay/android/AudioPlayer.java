package com.airplay.android;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Log;

/**
 * Writes decoded PCM to an {@link AudioTrack}, keeping the amount of audio waiting in the track
 * small and reporting back where the sound has actually got to.
 *
 * <p>The native ring and non-blocking writes bound buffered audio without depending on
 * playback-head progress. The timestamp readback provides the optional video lip-sync clock.
 */
public class AudioPlayer {
    private static final String TAG = "AudioPlayer";

    private final int SAMPLE_RATE;
    private final int BYTES_PER_FRAME; // stereo, 16 bit

    /** A fixed native ring bounds latency; the separate playback worker provides backpressure. */
    private static final int TARGET_BUFFER_MS = 200;
    private static final int MAX_BUFFER_MS = 240;
    private static final long MAX_WRITE_WAIT_NS = 250_000_000L;

    private AudioTrack audioTrack;
    private int minBufferFrames;
    private int startFrames;
    private int maxBufferFrames;

    /** Total frames accepted by the track, in the same origin as the playback head. */
    private long framesWritten;
    private boolean playbackStarted;
    private long prefillStartFrame;
    private int lastUnderrunCount;
    private long rebufferCount;
    private long lastPcmNs;

    /**
     * Sender time of the sample sitting at {@link #anchorFrame} in the track. Together they turn
     * any playback position into a point on the sender's timeline.
     */
    private long anchorFrame;
    private long anchorSenderUs = AvSync.NO_TIME;
    /** How often the output timestamp is read back, in packets of about 11ms each. */
    private static final int CLOCK_POLL_PACKETS = 100;

    // getPlaybackHeadPosition() is a 32 bit frame counter, unwrapped here into headBase/lastHead
    private long headBase;
    private int lastHead;

    private long packetCount;
    private long droppedPackets;
    /** AudioTrack timing estimate, excluding sender/network and external TV audio processing. */
    private static volatile int sOutputLatencyMs = -1;

    public AudioPlayer() { this(44100, 2); }
    public AudioPlayer(int sampleRate, int channels) {
        SAMPLE_RATE = sampleRate;
        BYTES_PER_FRAME = channels * 2;
        try {
            int channelConfig = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;

            int minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, channelConfig, encoding);
            if (minBufferSize <= 0) throw new IllegalStateException("Invalid AudioTrack minimum buffer");
            minBufferFrames = (minBufferSize + BYTES_PER_FRAME - 1) / BYTES_PER_FRAME;
            int requestedFrames = Math.max(SAMPLE_RATE * TARGET_BUFFER_MS / 1000, minBufferFrames * 2);
            int bufferSize = Math.max(requestedFrames, SAMPLE_RATE * MAX_BUFFER_MS / 1000) * BYTES_PER_FRAME;

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channelConfig)
                    .setEncoding(encoding)
                    .build();

            // Keep enough PCM in the native ring to absorb the sender's bursty UDP delivery.
            audioTrack = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            // Start while filling the ring: its size need not be a multiple of one PCM packet.
            maxBufferFrames = audioTrack.getBufferCapacityInFrames();
            int granted = audioTrack.setBufferSizeInFrames(requestedFrames);
            if (granted <= 0) granted = audioTrack.getBufferSizeInFrames();
            startFrames = granted > 0 ? granted : requestedFrames;
            Log.i(TAG, "AudioTrack initialized, buffer=" + (startFrames * 1000 / SAMPLE_RATE)
                    + "ms, minimum=" + (minBufferFrames * 1000 / SAMPLE_RATE) + "ms");
        } catch (Exception e) {
            Log.e(TAG, "Failed to init AudioTrack", e);
        }
    }

    /**
     * Sets the playback gain, which is how the sender's volume slider reaches the speakers.
     *
     * <p>Applied to the track rather than to the samples: the track scales in the mixer, so the
     * decoded PCM is left alone and the audio clock published from it stays exactly as it was.
     * A track carries no gain over from the one before it, so the caller has to reapply this to
     * every track a session builds.
     *
     * @param gain 0 for silence, 1 for the samples as they arrive
     */
    public synchronized void setVolume(float gain) {
        AudioTrack track = audioTrack;
        if (track == null) return;
        try {
            track.setVolume(gain);
            Log.i(TAG, "Volume set to " + gain);
        } catch (Exception e) {
            Log.w(TAG, "Could not set the volume to " + gain, e);
        }
    }

    /**
     * Writes one decoded packet. Synchronised against {@link #release}, which now happens at the end
     * of every session rather than only when the app goes away: without it a teardown could pull the
     * track out from under a write. The monitor is uncontended in the ordinary case, one packet every
     * eleven milliseconds against nothing else.
     */
    public synchronized void play(byte[] audio, long rtpTime) {
        AudioTrack track = audioTrack;
        if (track == null || audio.length == 0) return;
        try {
            packetCount++;
            long nowNs = System.nanoTime();
            int underruns = track.getUnderrunCount();
            if (playbackStarted && underruns > lastUnderrunCount) {
                // After a sender pause, an empty track restarts on the first small packet.
                // Refill once before resuming so every later network burst has a reserve again.
                track.pause();
                // Grow only for starvation during active delivery, never for a normal long pause.
                if (lastPcmNs != 0 && nowNs - lastPcmNs < 500_000_000L && startFrames < maxBufferFrames) {
                    int requested = Math.min(maxBufferFrames, startFrames + SAMPLE_RATE * 40 / 1000);
                    int granted = track.setBufferSizeInFrames(requested);
                    if (granted > 0) startFrames = granted;
                }
                playbackStarted = false;
                prefillStartFrame = framesWritten;
                rebufferCount++;
                sOutputLatencyMs = -1;
                AvSync.onAudioStopped();
            }
            lastUnderrunCount = underruns;
            lastPcmNs = nowNs;

            // The native ring bounds the output queue; this worker waits briefly for free space.
            // Always attempt writes after an underrun: they restart a disabled AudioTrack.
            writeAll(track, audio, rtpTime);

            if (playbackStarted && packetCount % CLOCK_POLL_PACKETS == 0) {
                publishAudioClock(track);
            }
            if (playbackStarted && packetCount % 500 == 0) {
                reportLatency(track, queuedFrames(track));
            }
        } catch (Exception e) {
            Log.e(TAG, "Error writing audio", e);
        }
    }

    /**
     * Retries a partial/non-blocking write on the playback worker, with a deadline and interrupt
     * support. Only accepted frames advance the sample counter and the audio-clock anchor.
     */
    private void writeAll(AudioTrack track, byte[] audio, long rtpTime) {
        // Pin this packet's first sample to its position in the track before writing it, so the
        // playback position can later be read back as a point on the sender's timeline
        long senderUs = AvSync.senderUsForRtp(rtpTime);
        long firstFrame = framesWritten;

        int offset = 0;
        long deadline = System.nanoTime() + MAX_WRITE_WAIT_NS;
        while (offset < audio.length && !Thread.currentThread().isInterrupted()) {
            int written = track.write(audio, offset, audio.length - offset,
                    AudioTrack.WRITE_NON_BLOCKING);
            if (written < 0) { Log.w(TAG, "AudioTrack.write failed: " + written); break; }
            if (written == 0) {
                if (!playbackStarted) {
                    // pause() preserves queued PCM; the ring may fill before a whole new
                    // prefill was written. A full native ring is ready to resume as well.
                    startPlayback(track);
                    continue;
                }
                if (System.nanoTime() >= deadline) break;
                // This is the dedicated playback thread, never the UDP or codec worker.
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
                continue;
            }
            offset += written;
            if (!playbackStarted && framesWritten + offset / BYTES_PER_FRAME - prefillStartFrame >= startFrames) {
                // A partial write can fill the ring. Start now so the rest of this packet can
                // drain into it instead of waiting for a deadline on a track still stopped.
                startPlayback(track);
            }
        }
        if (offset > 0 && senderUs != AvSync.NO_TIME) {
            anchorFrame = firstFrame;
            anchorSenderUs = senderUs;
        }
        framesWritten += offset / BYTES_PER_FRAME;
        if (offset < audio.length) droppedPackets++;
    }

    private void startPlayback(AudioTrack track) {
        lastUnderrunCount = track.getUnderrunCount();
        track.play();
        playbackStarted = true;
    }

    /**
     * Reads back which sample has actually reached the output and when, and republishes it as a
     * point on the sender's timeline. This is the measurement the video side schedules against;
     * using the presentation timing actually exposed by AudioTrack.
     */
    private void publishAudioClock(AudioTrack track) {
        if (anchorSenderUs == AvSync.NO_TIME) return;
        AudioTimestamp ts = new AudioTimestamp();
        if (!track.getTimestamp(ts) || ts.framePosition > framesWritten
                || Math.abs(System.nanoTime() - ts.nanoTime) > 500_000_000L) {
            AvSync.onAudioStopped();
            return;
        }
        long senderUs = anchorSenderUs
                + (ts.framePosition - anchorFrame) * 1_000_000L / SAMPLE_RATE;
        AvSync.onAudioPresenting(ts.nanoTime, senderUs);
    }

    /** Frames handed over but not yet played, i.e. the delay the track is currently adding. */
    private long queuedFrames(AudioTrack track) {
        if (!playbackStarted) return framesWritten;
        int head = track.getPlaybackHeadPosition();
        if (Integer.compareUnsigned(head, lastHead) < 0) {
            headBase += 1L << 32; // the counter is 32 bit and wraps after about 27 hours
        }
        lastHead = head;
        long played = headBase + (head & 0xFFFFFFFFL);
        long queued = framesWritten - played;
        return queued > 0 ? queued : 0;
    }

    /** Estimates write-position timing from AudioTrack, excluding sender/network and TV processing. */
    private void reportLatency(AudioTrack track, long queued) {
        int totalMs = -1;
        AudioTimestamp ts = new AudioTimestamp();
        if (track.getTimestamp(ts) && ts.framePosition > 0 && ts.framePosition <= framesWritten
                && Math.abs(System.nanoTime() - ts.nanoTime) <= 500_000_000L) {
            long aheadFrames = framesWritten - ts.framePosition;
            long presentedAtNs = ts.nanoTime + aheadFrames * 1_000_000_000L / SAMPLE_RATE;
            totalMs = (int) Math.max(0, (presentedAtNs - System.nanoTime()) / 1_000_000L);
        }
        sOutputLatencyMs = totalMs;
        int underruns = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ? track.getUnderrunCount() : -1;
        Log.i(TAG, "Packet #" + packetCount + ": queued=" + (queued * 1000 / SAMPLE_RATE)
                + "ms, output=" + totalMs + "ms, dropped=" + droppedPackets
                + ", underruns=" + underruns + ", head=" + lastHead);
    }

    /**
     * Last AudioTrack timing estimate, or -1 while no recent valid timestamp is available.
     */
    public static int getOutputLatencyMs() {
        return sOutputLatencyMs;
    }

    public synchronized void dump(java.io.PrintWriter out) {
        out.println("audio_packets=" + packetCount);
        out.println("audio_frames_written=" + framesWritten);
        out.println("audio_playback_started=" + playbackStarted);
        out.println("audio_packets_dropped=" + droppedPackets);
        out.println("audio_rebuffers=" + rebufferCount);
        out.println("audio_output_latency_ms=" + sOutputLatencyMs);
        AudioTrack track = audioTrack;
        if (track != null) {
            out.println("audio_head_backlog_estimate_frames=" + queuedFrames(track));
            out.println("audio_min_buffer_frames=" + minBufferFrames);
            out.println("audio_playback_head=" + lastHead);
            out.println("audio_buffer_frames=" + track.getBufferSizeInFrames());
            out.println("audio_buffer_capacity_frames=" + maxBufferFrames);
            out.println("audio_underruns=" + track.getUnderrunCount());
        }
    }

    public synchronized void release() {
        AudioTrack track = audioTrack;
        audioTrack = null;
        sOutputLatencyMs = -1;
        AvSync.onAudioStopped();
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.stop();
            } catch (Exception e) { /* ignore */ }
            track.release();
        }
    }
}
