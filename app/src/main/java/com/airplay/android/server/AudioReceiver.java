package com.airplay.android.server;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import com.airplay.android.AudioPlayer;
import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Receives UDP without blocking on the codec; reorders decrypted access units before AAC decode. */
public class AudioReceiver implements Runnable {
    private static final String TAG = "AudioReceiver";
    private static final java.util.concurrent.atomic.AtomicReference<AudioReceiver> CURRENT =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile long receivedAudioPackets, encodedDrops, pcmDrops, sequenceGaps, decodeErrors, decryptErrors, duplicatePackets;
    private volatile long decodeTotalNs, decodeMaxNs, lastPacketNs;
    private volatile long lastUniquePacketNs, maxArrivalGapNs, maxShortArrivalGapNs, arrivalGapsOver60Ms;
    private volatile long concealedPackets;
    private long inputWaits, inputWaitMaxNs, invalidInputBuffers;
    private final CodecInput input = new CodecInput() {
        public int dequeue(long timeoutUs) { return decoder.dequeueInputBuffer(timeoutUs); }
        public void drainOutput() { drain(0); }
    };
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
            out.println("audio_input_waits=" + receiver.inputWaits);
            out.println("audio_input_wait_max_ns=" + receiver.inputWaitMaxNs);
            out.println("audio_invalid_input_buffers=" + receiver.invalidInputBuffers);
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
    private final InetAddress local, peer;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final ArrayBlockingQueue<byte[]> encodedPool = new ArrayBlockingQueue<>(50);
    private final ArrayBlockingQueue<byte[]> pcmPool = new ArrayBlockingQueue<>(22);
    private int outstanding;
    private long drainUntil;
    private Runnable ended;
    private volatile DatagramSocket socket;
    private int port;
    private MediaCodec decoder;
    private boolean decoderStarted = false;
    private volatile Thread playbackThread;
    private final Object playbackLock = new Object();
    private final RtpPacketHistory packetHistory = new RtpPacketHistory();
    private volatile long receiveDuplicates;
    private volatile Thread decodeThread;
    private volatile int generation;
    private final ArrayBlockingQueue<EncodedFrame> encodedQueue = new ArrayBlockingQueue<>(32);
    private static final class EncodedFrame {
        final byte[] bytes; final long rtp; final int sequence, generation, length;
        EncodedFrame(byte[] bytes, long rtp, int sequence, int generation, int length) {
            this.length=length;
            this.bytes=bytes; this.rtp=rtp; this.sequence=sequence; this.generation=generation;
        }
    }
    /** Set by {@link #stop()} so the loops can tell a shutdown apart from a real failure. */
    private volatile boolean stopping;

    // PCM playback queue (decouples receive/decode from playback)
    private final ArrayBlockingQueue<PcmFrame> pcmQueue = new ArrayBlockingQueue<>(QUEUE_MAX_FRAMES);
    private final ArrayDeque<Gap> pendingGaps = new ArrayDeque<>();

    private static final class Gap {
        final int packets;
        final long nextRtp;
        Gap(int packets, long nextRtp) { this.packets = packets; this.nextRtp = nextRtp; }
    }

    private byte[] take(ArrayBlockingQueue<byte[]> pool, int size) {
        byte[] bytes = pool.poll();
        return bytes != null && bytes.length == size ? bytes : new byte[size];
    }

    private void recycle(PcmFrame frame) {
        if (frame != null && frame.pcm != silence && frame.pcm.length == silence.length)
            pcmPool.offer(frame.pcm);
    }

    private final byte[] silence;
    void onEnded(Runnable listener) { ended = listener; }
    long lastActivityNs() { return lastPacketNs; }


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
                         int sampleRate, int channels, InetAddress local, InetAddress peer) {
        this.airPlay = airPlay;
        this.callback = callback;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.local = local;
        this.peer = peer;
        this.silence = new byte[480 * channels * 2];
    }

    public synchronized void open() throws Exception {
        if (stopping) throw new IllegalStateException("Closed");
        socket = new DatagramSocket(new InetSocketAddress(local, 0));
        port = socket.getLocalPort();
        initAacEldDecoder();
        if (!decoderStarted) { stop(); throw new IllegalStateException("AAC-ELD decoder unavailable"); }
        CURRENT.set(this);
    }

    @Override
    public void run() {
        try {
            if (stopping) return;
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
                if (peer != null && !peer.equals(packet.getAddress())) continue;

                int pktLen = packet.getLength();
                if (pktLen <= 12) continue;

                packetCount++;
                byte[] data = packet.getData();

                // Everything on this port gets decrypted and handed to the AAC decoder, so what
                // is not audio has to be turned away here: a stray packet decrypts to noise and
                // the decoder carries that noise into the frames around it.
                int rtp = (data[1] & 0x7F) == TYPE_RESEND ? 4 : 0;
                if (rtp != 0 && (data[0] & 0xFF) != 0x80) continue;
                // Reject short payloads (including four-byte keepalives) and malformed
                // retransmissions before their sequence number can suppress a valid copy.
                int length = pktLen - rtp - 12;
                if (length <= 4 || (data[rtp] & 0xFF) != 0x80 || (data[rtp + 1] & 0x7F) != TYPE_AUDIO) continue;

                int seqnum = ((data[rtp + 2] & 0xFF) << 8) | (data[rtp + 3] & 0xFF);
                long rtpTime = ((data[rtp + 4] & 0xFFL) << 24) | ((data[rtp + 5] & 0xFFL) << 16)
                        | ((data[rtp + 6] & 0xFFL) << 8) | (data[rtp + 7] & 0xFFL);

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
                    byte[] payload = take(encodedPool, 4096);
                    System.arraycopy(data, rtp + 12, payload, 0, length);
                    try {
                        airPlay.decryptAudio(payload, length);
                    } catch (Exception e) {
                        encodedPool.offer(payload);
                        decryptErrors++;
                        continue;
                    }
                    EncodedFrame frame = new EncodedFrame(payload, rtpTime, seqnum, packetGeneration, length);
                    if (!encodedQueue.offer(frame)) {
                        EncodedFrame discarded = encodedQueue.poll();
                        if (discarded != null) {
                            encodedDrops++;
                            encodedPool.offer(discarded.bytes);
                        }
                        encodedQueue.offer(frame);
                    }
                } catch (Exception e) {
                    if (packetCount <= 5) Log.e(TAG, "Error packet #" + packetCount, e);
                }
            }
        } catch (Exception e) {
            if (!stopping) Log.e(TAG, "Audio receiver error", e);
        } finally {
            boolean unexpected = !stopping;
            stop();
            if (unexpected && ended != null) ended.run();
        }
    }

    public synchronized void flush() {
        if (stopping) return;
        generation++;
        EncodedFrame encoded;
        while ((encoded = encodedQueue.poll()) != null) encodedPool.offer(encoded.bytes);
        PcmFrame pcm;
        while ((pcm = pcmQueue.poll()) != null) recycle(pcm);
        pendingGaps.clear();
        outstanding = 0;
        try {
            if (decoderStarted) decoder.flush();
        } finally {
            synchronized (playbackLock) { com.airplay.android.AudioOutput.flush(); }
        }
    }

    /** All MediaCodec access is serialized here, including rollback before run(). */
    public synchronized void stop() {
        if (stopping) return;
        stopping = true;
        CURRENT.compareAndSet(this, null);
        if (socket != null) socket.close();
        if (playbackThread != null) playbackThread.interrupt();
        if (decodeThread != null) decodeThread.interrupt();
        synchronized (playbackLock) { /* wait for any active write */ }
        if (decoder != null) {
            try { if (decoderStarted) decoder.stop(); }
            catch (RuntimeException failure) { Log.w(TAG, "AAC stop failed", failure); }
            finally {
                try { decoder.release(); }
                catch (RuntimeException failure) { Log.w(TAG, "AAC release failed", failure); }
                decoder = null;
                decoderStarted = false;
            }
        }
    }

    private void playbackLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        Log.i(TAG, "Playback thread started");
        boolean checkShortSound = false;
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            try {
                // One deadline after the last packet. stop() interrupts a drained worker.
                PcmFrame frame = checkShortSound
                        ? pcmQueue.poll(AudioPlayer.SHORT_SOUND_DELAY_NS, TimeUnit.NANOSECONDS)
                        : pcmQueue.take();
                checkShortSound = frame != null;
                if (frame != null) {
                    try { deliverPcm(frame); } finally { recycle(frame); }
                } else synchronized (playbackLock) {
                    if (!stopping) com.airplay.android.AudioOutput.idle();
                }
            } catch (InterruptedException e) {
                break;
            } catch (RuntimeException failure) {
                if (!stopping) {
                    Log.e(TAG, "Audio output stopped", failure);
                    socket.close(); // wake the owner, which unwinds the audio session
                }
                break;
            }
        }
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
        while (!pendingGaps.isEmpty()) {
            Gap gap = pendingGaps.peekFirst();
            int delta = (int) (frame.rtpTime - gap.nextRtp); // RTP wraps at 32 bits.
            if (delta < 0) break;
            pendingGaps.removeFirst();
            if (delta == 0) enqueueSilence(gap.packets, gap.nextRtp);
        }
        if (!pcmQueue.offer(frame)) {
            // Queue full - drop oldest frame (like reference AUDIO_QUEUE_MAX_FRAMES limit)
            pcmDrops++;
            recycle(pcmQueue.poll());
            pcmQueue.offer(frame);
        }
    }

    private void decodeLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        EncodedFrame[] window = new EncodedFrame[16];
        int size = 0, expected = -1, epoch = generation;
        long deadline = 0;
        try {
            while (!stopping) {
                long wait = deadline == 0 ? 50_000_000L : Math.max(0, deadline - System.nanoTime());
                if (outstanding > 0 && System.nanoTime() < drainUntil) wait = Math.min(wait, 2_000_000L);
                EncodedFrame incoming = deadline == 0 && outstanding == 0
                        ? encodedQueue.take() : encodedQueue.poll(wait, TimeUnit.NANOSECONDS);
                synchronized (this) {
                    if (stopping) break;
                    if (epoch != generation) {
                        while (size > 0) encodedPool.offer(window[--size].bytes);
                        expected = -1;
                        deadline = 0;
                        epoch = generation;
                    }
                    if (incoming != null) {
                        if (expected < 0 && incoming.generation == epoch) expected = incoming.sequence;
                        int index = 0;
                        while (index < size && window[index].sequence != incoming.sequence) index++;
                        if (incoming.generation != epoch || index < size || seqCmp(incoming.sequence, expected) < 0) {
                            duplicatePackets++;
                            encodedPool.offer(incoming.bytes);
                        } else window[size++] = incoming;
                    }
                    if (outstanding > 0) drain(0);
                    while (size > 0) {
                        int closest = 0, distance = 65536;
                        for (int i = 0; i < size; i++) {
                            int delta = (window[i].sequence - expected) & 65535;
                            if (delta < distance) { distance = delta; closest = i; }
                        }
                        if (distance > 0) {
                            if (deadline == 0) deadline = System.nanoTime() + 20_000_000L;
                            if (System.nanoTime() < deadline && size < window.length) break;
                            sequenceGaps += distance;
                            concealGap(distance, window[closest].rtp);
                        }
                        EncodedFrame frame = window[closest];
                        window[closest] = window[--size];
                        window[size] = null;
                        expected = (frame.sequence + 1) & 65535;
                        deadline = 0;
                        long begin = System.nanoTime();
                        try { decode(frame); }
                        finally { encodedPool.offer(frame.bytes); }
                        long elapsed = System.nanoTime() - begin;
                        decodeTotalNs += elapsed;
                        decodeMaxNs = Math.max(decodeMaxNs, elapsed);
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            decodeErrors++;
            if (!stopping) {
                Log.e(TAG, "AAC decoder stopped", failure);
                socket.close();
            }
        }
    }

    /** Preserve short missing intervals without turning sender-suppressed silence into a backlog. */
    void concealGap(int packets, long nextRtp) {
        if (packets <= 0 || packets > 16) return;
        // A non-blocking drain can leave earlier audio in the decoder. Insert silence
        // immediately before the matching output, never ahead of those earlier samples.
        if (outstanding > 0) {
            if (pendingGaps.size() == QUEUE_MAX_FRAMES) pendingGaps.removeFirst();
            pendingGaps.addLast(new Gap(packets, nextRtp));
            return;
        }
        enqueueSilence(packets, nextRtp);
    }

    private void enqueueSilence(int packets, long nextRtp) {
        int count = Math.min(packets, Math.max(0, pcmQueue.remainingCapacity() - 1));
        if (count == 0) return;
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
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);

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

    interface CodecInput {
        int dequeue(long timeoutUs);
        void drainOutput();
    }

    // A burst can occupy every AAC input buffer for longer than a packet period.
    // Preserve this access unit and drain output while waiting on the decode worker.
    // Never block UDP or wait indefinitely on a failed codec.
    static int awaitInput(CodecInput codec, java.util.function.LongSupplier clock, long startNs) {
        while (!Thread.currentThread().isInterrupted()) {
            codec.drainOutput();
            int index = codec.dequeue(1500);
            if (index >= 0) return index;
            if (clock.getAsLong() - startNs >= 100_000_000L) break;
        }
        throw new IllegalStateException("AAC input stalled");
    }

    private void decode(EncodedFrame frame) {
        int input = decoder.dequeueInputBuffer(0);
        if (input < 0) {
            inputWaits++;
            long start = System.nanoTime();
            input = awaitInput(this.input, System::nanoTime, start);
            inputWaitMaxNs = Math.max(inputWaitMaxNs, System.nanoTime() - start);
        }
        ByteBuffer data = decoder.getInputBuffer(input);
        if (data == null || data.capacity() < frame.length) {
            invalidInputBuffers++;
            decoder.queueInputBuffer(input, 0, 0, frame.rtp, 0);
            encodedDrops++;
            return;
        }
        data.clear();
        data.put(frame.bytes, 0, frame.length);
        decoder.queueInputBuffer(input, 0, frame.length, frame.rtp, 0);
        outstanding++;
        drainUntil = System.nanoTime() + 30_000_000L;
        drain(0);
    }

    private void drain(long timeoutUs) {
        for (int count = 0; count < 32; count++) {
            int index = decoder.dequeueOutputBuffer(info, timeoutUs);
            timeoutUs = 0;
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = decoder.getOutputFormat();
                if (format.getInteger(MediaFormat.KEY_SAMPLE_RATE) != sampleRate
                        || format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels
                        || (format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        && format.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT))
                    throw new IllegalStateException("Unexpected AAC output format");
                continue;
            }
            if (index < 0) continue;
            try {
                ByteBuffer buffer = decoder.getOutputBuffer(index);
                if (buffer == null || info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                buffer.limit(info.offset + info.size);
                buffer.position(info.offset);
                byte[] pcm = take(pcmPool, info.size);
                buffer.get(pcm);
                decodedFrameCount++;
                outstanding = Math.max(0, outstanding - 1);
                pushToPlaybackQueue(new PcmFrame(pcm, info.presentationTimeUs, generation));
            } finally { decoder.releaseOutputBuffer(index, false); }
        }
    }

    public int getPort() {
        return port;
    }

}
