package com.airplay.android.server;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Receives UDP without blocking on the codec; reorders encrypted access units before AAC decode. */
public class AudioReceiver implements Runnable {
    private static final String TAG = "AudioReceiver";
    private static final java.util.concurrent.atomic.AtomicReference<AudioReceiver> CURRENT =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile long receivedAudioPackets, encodedDrops, pcmDrops, sequenceGaps, decodeErrors, decryptErrors, duplicatePackets;
    private volatile long decodeTotalNs, decodeMaxNs, lastPacketNs;
    private volatile long lastUniquePacketNs, maxArrivalGapNs, maxShortArrivalGapNs, arrivalGapsOver60Ms;
    private volatile long concealedPackets;
    public static void dump(java.io.PrintWriter out) {
        AudioReceiver receiver = CURRENT.get();
        out.println("audio_receiver_present=" + (receiver != null));
        if (receiver == null) return;
        synchronized (receiver) {
            out.println("audio_received_packets=" + receiver.receivedAudioPackets);
            out.println("audio_sample_rate=" + receiver.sampleRate);
            out.println("audio_channels=" + receiver.channels);
            out.println("audio_duplicate_packets=" + (receiver.duplicatePackets + receiver.receiveDuplicates));
            out.println("audio_decrypt_errors=" + receiver.decryptErrors);
            out.println("audio_max_arrival_gap_ms=" + receiver.maxArrivalGapNs / 1_000_000L);
            out.println("audio_max_arrival_gap_below_500ms=" + receiver.maxShortArrivalGapNs / 1_000_000L);
            out.println("audio_arrival_gaps_over_60ms=" + receiver.arrivalGapsOver60Ms);
            out.println("audio_encoded_pending=" + receiver.encodedQueue.size());
            out.println("audio_pcm_pending=" + receiver.pcmQueue.size());
            out.println("audio_encoded_drops=" + receiver.encodedDrops);
            out.println("audio_pcm_drops=" + receiver.pcmDrops);
            out.println("audio_sequence_gaps=" + receiver.sequenceGaps);
            out.println("audio_concealed_packets=" + receiver.concealedPackets);
            out.println("audio_decoded_packets=" + receiver.decodedFrameCount);
            out.println("audio_decode_errors=" + receiver.decodeErrors);
            out.println("audio_decode_mean_ns=" + (receiver.decodedFrameCount == 0 ? 0 : receiver.decodeTotalNs / receiver.decodedFrameCount));
            out.println("audio_decode_max_ns=" + receiver.decodeMaxNs);
            out.println("audio_last_packet_age_ms=" + (receiver.lastPacketNs == 0 ? -1 : (System.nanoTime()-receiver.lastPacketNs)/1000000));
        }
    }

    private static final int QUEUE_MAX_FRAMES = 20; // Reference: AUDIO_QUEUE_MAX_FRAMES
    /** RTP payload type of an audio packet. */
    private static final int TYPE_AUDIO = 0x60;
    /** A retransmitted packet, which arrives with the original one wrapped behind a four byte head. */
    private static final int TYPE_RESEND = 0x56;

    private final AirPlay airPlay;
    private final VideoCallbackInterface callback;
    private final int sampleRate;
    private final int channels;
    private final boolean isAacEld;
    private volatile DatagramSocket socket;
    private int port;
    private MediaCodec decoder;
    private boolean decoderStarted = false;
    private Thread playbackThread;
    private final Object playbackLock = new Object();
    private final RtpPacketHistory packetHistory = new RtpPacketHistory();
    private volatile long receiveDuplicates;
    private Thread decodeThread;
    private volatile int generation;
    private final ArrayBlockingQueue<EncodedFrame> encodedQueue = new ArrayBlockingQueue<>(32);
    private static final class EncodedFrame {
        final byte[] bytes; final long rtp; final int sequence, generation;
        EncodedFrame(byte[] bytes, long rtp, int sequence, int generation) {
            this.bytes=bytes; this.rtp=rtp; this.sequence=sequence; this.generation=generation;
        }
    }
    /** Set by {@link #stop()} so the loops can tell a shutdown apart from a real failure. */
    private volatile boolean stopping;

    // PCM playback queue (decouples receive/decode from playback)
    private final ArrayBlockingQueue<PcmFrame> pcmQueue = new ArrayBlockingQueue<>(QUEUE_MAX_FRAMES);

    private int otherTypeCount;

    /** Decoded samples together with the sender's RTP timestamp of the packet they came from. */
    private static final class PcmFrame {
        final byte[] pcm;
        final long rtpTime;
        final int generation;
        PcmFrame(byte[] pcm, long rtpTime, int generation) {
            this.pcm = pcm;
            this.rtpTime = rtpTime;
            this.generation = generation;
        }
    }

    public AudioReceiver(AirPlay airPlay, VideoCallbackInterface callback,
                         int sampleRate, int channels, boolean isAacEld) {
        this.airPlay = airPlay;
        this.callback = callback;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.isAacEld = isAacEld;
    }

    public void open() throws Exception {
        socket = new DatagramSocket(new InetSocketAddress(0));
        port = socket.getLocalPort();
        if (isAacEld) {
            initAacEldDecoder();
            if (!decoderStarted) { stop(); throw new IllegalStateException("AAC-ELD decoder unavailable"); }
        }
        CURRENT.set(this);
    }

    @Override
    public void run() {
        try {
            if (socket == null) open();
            // Start playback thread (drains pcmQueue → AudioTrack)
            playbackThread = new Thread(this::playbackLoop, "AudioPlayback");
            playbackThread.setDaemon(true);
            playbackThread.start();
            decodeThread = new Thread(this::decodeLoop, "AudioDecode");
            decodeThread.start();

            Log.i(TAG, "Audio using AES-128-CBC (per AirplayServer reference)");

            byte[] buf = new byte[4096];
            int packetCount = 0;
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            while (!stopping) {
                packet.setLength(buf.length);
                socket.receive(packet);

                int pktLen = packet.getLength();
                if (pktLen <= 12) continue;

                packetCount++;
                byte[] data = packet.getData();

                // Everything on this port gets decrypted and handed to the AAC decoder, so what
                // is not audio has to be turned away here: a stray packet decrypts to noise and
                // the decoder carries that noise into the frames around it.
                if ((data[0] & 0xFF) != 0x80) continue;
                int payloadType = data[1] & 0x7F;
                int rtp = 0;
                if (payloadType == TYPE_RESEND) {
                    rtp = 4; // the original packet begins after the resend header
                } else if (payloadType != TYPE_AUDIO) {
                    otherTypeCount++;
                    if (otherTypeCount <= 3 || otherTypeCount % 500 == 0) {
                        Log.i(TAG, "Ignored " + otherTypeCount + " packets that are not audio,"
                                + " last type=" + payloadType + ", len=" + pktLen);
                    }
                    continue;
                }
                if (pktLen <= rtp + 12) continue;

                // Parse RTP sequence number and the 44100Hz timestamp the sender stamped the
                // packet with, which is what lines the sound up with the picture later on
                int seqnum = ((data[rtp + 2] & 0xFF) << 8) | (data[rtp + 3] & 0xFF);
                long rtpTime = ((data[rtp + 4] & 0xFFL) << 24) | ((data[rtp + 5] & 0xFFL) << 16)
                        | ((data[rtp + 6] & 0xFFL) << 8) | (data[rtp + 7] & 0xFFL);

                // Keepalive filter (reference: raop_buffer.c)
                if (pktLen == rtp + 16 && data[rtp + 12] == 0x00 && data[rtp + 13] == 0x68
                        && data[rtp + 14] == 0x34 && data[rtp + 15] == 0x00) {
                    continue;
                }

                try {
                    // Strip RTP header
                    receivedAudioPackets++;
                    lastPacketNs = System.nanoTime();
                    int packetGeneration = generation;
                    // AirPlay commonly sends three exact UDP copies. CBC resets per packet,
                    // so filtering copies here avoids decrypting/queueing the same AAC three times.
                    if (!packetHistory.markNew(seqnum, rtpTime, packetGeneration)) {
                        receiveDuplicates++;
                        continue;
                    }
                    long arrivalNs = System.nanoTime();
                    if (lastUniquePacketNs != 0) {
                        long gap = arrivalNs - lastUniquePacketNs;
                        maxArrivalGapNs = Math.max(maxArrivalGapNs, gap);
                        if (gap < 500_000_000L) maxShortArrivalGapNs = Math.max(maxShortArrivalGapNs, gap);
                        if (gap > 60_000_000L) arrivalGapsOver60Ms++;
                    }
                    lastUniquePacketNs = arrivalNs;
                    byte[] audioPayload = Arrays.copyOfRange(data, rtp + 12, pktLen);

                    // AES-128-CBC decrypt (per-packet reset)
                    try {
                        airPlay.decryptAudio(audioPayload, audioPayload.length);
                    } catch (Exception e) {
                        decryptErrors++;
                        if (packetCount <= 3) Log.w(TAG, "Audio decryption failed");
                        continue;
                    }

                    if (audioPayload.length > 4) {
                        EncodedFrame frame = new EncodedFrame(audioPayload, rtpTime, seqnum, packetGeneration);
                        if (!encodedQueue.offer(frame)) { encodedDrops++; encodedQueue.poll(); encodedQueue.offer(frame); }
                    }

                    if (packetCount <= 3 || packetCount % 500 == 0) {
                        Log.i(TAG, "Packet #" + packetCount + ": seq=" + seqnum +
                                ", len=" + pktLen + ", qSize=" + pcmQueue.size());
                    }
                } catch (Exception e) {
                    if (packetCount <= 5) Log.e(TAG, "Error packet #" + packetCount, e);
                }
            }
        } catch (Exception e) {
            if (!stopping) Log.e(TAG, "Audio receiver error", e);
        } finally {
            // Reached on teardown and on any failure alike. The AAC decoder in particular has to
            // go back: MediaCodec instances are a device wide resource, and a session that keeps
            // hold of one leaves fewer for the next.
            stopping = true;
            CURRENT.compareAndSet(this, null);
            if (playbackThread != null) playbackThread.interrupt();
            if (decodeThread != null) {
                decodeThread.interrupt();
                try { decodeThread.join(1000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (decoder != null) {
                try {
                    if (decoderStarted) decoder.stop();
                    decoder.release();
                } catch (Exception e) {
                    Log.w(TAG, "Error releasing the audio decoder", e);
                }
                decoder = null;
                decoderStarted = false;
            }
            if (socket != null) socket.close();
            Log.i(TAG, "Audio receiver stopped");
        }
    }

    /**
     * Ends the session. The receive loop sits in a read with no timeout, so interrupting the
     * thread would not budge it; closing the socket underneath is what wakes it, and the flag is
     * what tells it the exception that follows was asked for.
     */
    public synchronized void flush() {
        generation++;
        encodedQueue.clear();
        pcmQueue.clear();
        if (decoderStarted) decoder.flush();
        synchronized (playbackLock) {
            com.airplay.android.VideoHolder.releaseAudio();
            com.airplay.android.AvSync.reset();
        }
    }

    public synchronized void stop() {
        stopping = true;
        CURRENT.compareAndSet(this, null);
        if (socket != null) socket.close();
        if (playbackThread != null) playbackThread.interrupt();
        synchronized (playbackLock) { /* Drain any callback before its AudioTrack is released. */ }
    }

    /**
     * Playback thread: drains pcmQueue and writes to AudioTrack via callback
     */
    private void playbackLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        Log.i(TAG, "Playback thread started");
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            try {
                PcmFrame frame = pcmQueue.poll(100, TimeUnit.MILLISECONDS);
                // The check is repeated after the wait: a frame picked up just as the session
                // ends must not be handed on, or it would build the playback path back up
                // moments after it was torn down
                if (frame != null && !stopping) {
                    deliverPcm(frame);
                }
            } catch (InterruptedException e) {
                break;
            }
        }
        Log.i(TAG, "Playback thread stopped");
    }

    private void deliverPcm(PcmFrame frame) {
        synchronized (playbackLock) {
            if (!stopping && frame.generation == generation) callback.onAudio(frame.pcm, frame.rtpTime);
        }
    }

    /**
     * Push PCM to playback queue (non-blocking, drops oldest if full like reference)
     */
    private void pushToPlaybackQueue(PcmFrame frame) {
        if (!pcmQueue.offer(frame)) {
            // Queue full - drop oldest frame (like reference AUDIO_QUEUE_MAX_FRAMES limit)
            pcmDrops++;
            pcmQueue.poll();
            pcmQueue.offer(frame);
        }
    }

    private void decodeLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        java.util.Map<Integer, EncodedFrame> pending = new java.util.HashMap<>();
        int expected = -1, currentGeneration = generation;
        long gapSince = 0;
        try {
            while (!stopping) {
                EncodedFrame incoming = encodedQueue.poll(10, TimeUnit.MILLISECONDS);
                synchronized (this) {
                    if (currentGeneration != generation) {
                        pending.clear(); expected = -1; gapSince = 0; currentGeneration = generation;
                    }
                    if (incoming != null && incoming.generation == generation) {
                        if (expected < 0) expected = incoming.sequence;
                        if (seqCmp(incoming.sequence, expected) >= 0) {
                            if (pending.putIfAbsent(incoming.sequence, incoming) != null) duplicatePackets++;
                        } else duplicatePackets++;
                    }
                    if (!pending.isEmpty() && !pending.containsKey(expected)) {
                        if (gapSince == 0) gapSince = System.nanoTime();
                        if (System.nanoTime() - gapSince >= 20_000_000L || pending.size() >= 16) {
                            int closest = -1, distance = 65536;
                            for (int sequence : pending.keySet()) {
                                int delta = (sequence - expected) & 65535;
                                if (delta < distance) { closest = sequence; distance = delta; }
                            }
                            sequenceGaps += (closest - expected) & 65535;
                            concealGap(distance, pending.get(closest).rtp);
                            expected = closest; gapSince = 0;
                        }
                    }
                    EncodedFrame frame;
                    while ((frame = pending.remove(expected)) != null) {
                        expected = (expected + 1) & 65535; gapSince = 0;
                        long begin = System.nanoTime();
                        PcmFrame pcm = decodeAacEld(frame.bytes, frame.rtp);
                        long elapsed = System.nanoTime()-begin;
                        decodeTotalNs += elapsed; decodeMaxNs = Math.max(decodeMaxNs, elapsed);
                        if (pcm != null) pushToPlaybackQueue(pcm);
                    }
                }
            }
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    /** Preserve short missing intervals without turning sender-suppressed silence into a backlog. */
    void concealGap(int packets, long nextRtp) {
        if (packets <= 0 || packets > 16) return;
        int count = Math.min(packets, Math.max(0, pcmQueue.remainingCapacity() - 1));
        if (count == 0) return;
        byte[] silence = new byte[480 * channels * 2];
        for (int before = count; before > 0; before--) {
            pcmQueue.offer(new PcmFrame(silence, (nextRtp - before * 480L) & 0xffffffffL, generation));
            concealedPackets++;
        }
    }

    /**
     * Compares two RTP sequence numbers, which are 16 bit and wrap round, so 0 comes after 65535
     * rather than long before it. Half the space in either direction counts as ahead.
     */
    static int seqCmp(int a, int b) {
        int diff = (a - b) & 0xFFFF;
        if (diff > 0x8000) return -1;
        if (diff == 0) return 0;
        return 1;
    }

    private void initAacEldDecoder() {
        try {
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_AAC);
            format.setInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate);
            format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel.AACObjectELD);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2048);

            // Reference: raop_buffer.c AAC-ELD CSD
            int index;
            switch (sampleRate) {
                case 48000: index = 3; break; case 44100: index = 4; break;
                case 24000: index = 6; break; case 16000: index = 8; break;
                default: throw new IllegalArgumentException("Unsupported AAC-ELD sample rate");
            }
            int asc = (31 << 27) | (7 << 21) | (index << 17) | (channels << 13) | (1 << 12);
            byte[] csd = ByteBuffer.allocate(4).putInt(asc).array();
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd));

            decoder.configure(format, null, null, 0);
            decoder.start();
            decoderStarted = true;
            Log.i(TAG, "AAC-ELD decoder initialized, sr=" + sampleRate + ", ch=" + channels);
        } catch (Exception e) {
            Log.e(TAG, "Failed to init AAC-ELD decoder", e);
            decoderStarted = false;
            if (decoder != null) {
                try { decoder.release(); } catch (Exception ignored) { }
                decoder = null;
            }
        }
    }

    private int decodedFrameCount = 0;

    private synchronized PcmFrame decodeAacEld(byte[] aacData, long rtpTime) {
        try {
            int inputIndex = decoder.dequeueInputBuffer(10000);
            if (inputIndex >= 0) {
                ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                if (inputBuffer != null) {
                    inputBuffer.clear();
                    inputBuffer.put(aacData);
                    decoder.queueInputBuffer(inputIndex, 0, aacData.length, rtpTime, 0);
                }
            } else {
                Log.w(TAG, "No input buffer available");
                return null;
            }

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            int outputIndex;
            do {
                outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 1000);
                if (outputIndex >= 0) {
                    ByteBuffer outputBuffer = decoder.getOutputBuffer(outputIndex);
                    byte[] pcm = null;
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        pcm = new byte[bufferInfo.size];
                        outputBuffer.position(bufferInfo.offset);
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        outputBuffer.get(pcm);
                        decodedFrameCount++;
                        if (decodedFrameCount <= 3 || decodedFrameCount % 500 == 0) {
                            Log.i(TAG, "Decoded #" + decodedFrameCount + ", pcm=" + pcm.length + "B");
                        }
                    }
                    decoder.releaseOutputBuffer(outputIndex, false);
                    return pcm == null ? null : new PcmFrame(pcm, bufferInfo.presentationTimeUs, generation);
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "Output format: " + decoder.getOutputFormat());
                }
            } while (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED);
        } catch (Exception e) {
            decodeErrors++;
            Log.e(TAG, "Decode error", e);
        }
        return null;
    }

    public int getPort() {
        return port;
    }

    private static String bytesToHex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            sb.append(String.format("%02x", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
