package com.airplay.android.server;

import android.os.Process;
import java.net.InetAddress;
import android.util.Log;

import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class MirroringReceiver implements Runnable {
    private static final String TAG = "MirroringReceiver";
    private static final int HEADER_SIZE = 128;
    private static final int MAX_PAYLOAD_SIZE = 2 * 1024 * 1024;
    /**
     * Mirroring bursts several hundred kilobytes at a time on a key frame. A receive window this
     * large keeps the sender from stalling while a frame is being decrypted.
     */
    private static final int SOCKET_RECEIVE_BUFFER = 1024 * 1024;

    private final int port;
    private final AirPlay airPlay;
    private final VideoCallbackInterface callback;
    private volatile ServerSocket serverSocket;
    private volatile Socket client;
    /** Set by {@link #stop()} so the loop can tell a shutdown apart from a real failure. */
    private volatile boolean stopping;
    private volatile Thread receiverThread;
    private final InetAddress local, peer;
    private Runnable ended;
    private volatile long lastActivity;

    public MirroringReceiver(int port, AirPlay airPlay, VideoCallbackInterface callback) {
        this(port, airPlay, callback, null, null);
    }

    MirroringReceiver(int port, AirPlay airPlay, VideoCallbackInterface callback, InetAddress local, InetAddress peer) {
        this.port = port;
        this.airPlay = airPlay;
        this.callback = callback;
        this.local = local;
        this.peer = peer;
    }

    int dataPort() { return serverSocket.getLocalPort(); }
    void onEnded(Runnable listener) { ended = listener; }
    long lastActivityNs() { return lastActivity; }

    /**
     * Binds the listening socket on the caller's thread, before {@link #run()} starts. The sender
     * opens the mirroring connection the instant it has the SETUP reply, so the port has to be
     * accepting by then or the connection is refused; binding here rather than on the receiver
     * thread removes that race without the old fixed sleep, and a port clash surfaces to the caller
     * instead of being lost on the receiver thread.
     */
    public void open() throws IOException {
        serverSocket = new ServerSocket();
        try {
            serverSocket.setReuseAddress(true);
            serverSocket.setReceiveBufferSize(SOCKET_RECEIVE_BUFFER);
            try {
                serverSocket.bind(new InetSocketAddress(local, port));
            } catch (java.net.BindException occupied) {
                // Some TVs have another receiver on 7000. RTSP negotiates the actual data port.
                if (port == 0) throw occupied;
                serverSocket.close();
                serverSocket = new ServerSocket();
                serverSocket.setReceiveBufferSize(SOCKET_RECEIVE_BUFFER);
                serverSocket.bind(new InetSocketAddress(local, 0));
            }
            serverSocket.setSoTimeout(15000);
        } catch (IOException failure) {
            closeQuietly();
            throw failure;
        }
    }

    @Override
    public void run() {
        receiverThread = Thread.currentThread();
        // This thread does nothing but drain the socket and decrypt; if it loses the CPU the
        // sender's window fills up and the picture stutters, so it runs above the default
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try {
            while (!stopping) {
                Socket accepted = serverSocket.accept();
                if (peer == null || peer.equals(accepted.getInetAddress())) {
                    client = accepted;
                    break;
                }
                accepted.close();
            }
            if (stopping) return;
            client.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(client.getInputStream(), 64 * 1024));

            byte[] headerBuf = new byte[HEADER_SIZE];
            ByteBuffer header = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN);
            while (!stopping) {
                // Read header (128 bytes, little-endian)
                in.readFully(headerBuf, 0, HEADER_SIZE);

                header.clear();
                int payloadSize = header.getInt(0);
                short payloadType = (short) (header.getShort(4) & 0xFF);
                // short payloadOption = header.getShort(6);

                if (payloadSize <= 0 || payloadSize > MAX_PAYLOAD_SIZE) {
                    Log.w(TAG, "Invalid payload size: " + payloadSize);
                    throw new IOException("Invalid mirroring payload size");
                }

                // Read payload
                byte[] payload = new byte[payloadSize];
                in.readFully(payload, 0, payloadSize);

                if (payloadType == 0) {
                    // Video data. The header carries the sender's NTP clock at offset 8, which is
                    // the same clock the RAOP sync packets stamp the audio with, so it is passed
                    // on untouched: the two only line up while they share an origin.
                    long senderUs = ntpToMicros(header.getLong(8));
                    airPlay.decryptVideo(payload);
                    processVideo(payload, senderUs);
                } else if (payloadType == 1) {
                    // A size announcement activates the UI and media locks. Validate first.
                    byte[] params = parseSpsPps(payload);
                    processVideoSize(header);
                    if (!stopping) callback.onSpsPps(params);
                }
                lastActivity = System.nanoTime();
            }
        } catch (EOFException e) {
            Log.i(TAG, "Mirroring client disconnected");
        } catch (Exception e) {
            if (!stopping) {
                Log.e(TAG, "Mirroring receiver error", e);
            }
        } finally {
            // Without this the listening socket outlives the thread and the next SETUP
            // cannot bind the mirroring port again
            closeQuietly();
            receiverThread = null;
            if (!stopping && ended != null) ended.run();
            Log.i(TAG, "Mirroring receiver stopped");
        }
    }

    /**
     * Ends the session. Both sockets are closed rather than the thread interrupted, because the
     * thread is parked in a blocking read that an interrupt does not reach.
     */
    public void stop() {
        stopping = true;
        closeQuietly();
        Thread reader = receiverThread;
        if (reader != null && reader != Thread.currentThread()) {
            reader.interrupt();
            try { reader.join(3000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private void closeQuietly() {
        if (client != null) {
            try { client.close(); } catch (Exception e) { /* ignore */ }
        }
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception e) { /* ignore */ }
        }
    }

    /** Converts an NTP timestamp as carried in the mirroring header into microseconds. */
    static long ntpToMicros(long ntp) {
        long seconds = (ntp >>> 32) & 0xFFFFFFFFL;
        long fraction = ntp & 0xFFFFFFFFL;
        return seconds * 1_000_000L + fraction * 1_000_000L / 0x1_0000_0000L;
    }

    /**
     * The header of a type=1 (SPS/PPS) packet carries the sender's video geometry as
     * little-endian floats: source size at offset 40/44 and encoded size at offset 56/60.
     */
    private void processVideoSize(ByteBuffer header) {
        int width = (int) header.getFloat(40);
        int height = (int) header.getFloat(44);
        int encodedWidth = (int) header.getFloat(56);
        int encodedHeight = (int) header.getFloat(60);

        if (!isPlausibleSize(width, height)) {
            width = encodedWidth;
            height = encodedHeight;
        }

        Log.i(TAG, "Video size from header: source=" + (int) header.getFloat(40) + "x" + (int) header.getFloat(44)
                + ", encoded=" + encodedWidth + "x" + encodedHeight);

        if (!stopping && isPlausibleSize(width, height)) {
            callback.onVideoFormat(width, height);
        }
    }

    private static boolean isPlausibleSize(int width, int height) {
        return width >= 16 && height >= 16 && width <= 8192 && height <= 8192;
    }

    private void processVideo(byte[] payload, long senderUs) {
        if (!convertToAnnexB(payload)) {
            throw new IllegalArgumentException("Malformed H.264 access unit");
        }
        if (!stopping) callback.onVideo(payload, senderUs);
    }

    /** Converts length-prefixed NAL units in place, rejecting every truncated/overflowing length. */
    static boolean convertToAnnexB(byte[] payload) {
        int offset = 0;
        if (payload.length == 0) return false;
        while (offset < payload.length) {
            if (payload.length - offset < 4) return false;
            int length = ((payload[offset] & 255) << 24) | ((payload[offset + 1] & 255) << 16)
                    | ((payload[offset + 2] & 255) << 8) | (payload[offset + 3] & 255);
            if (length <= 0 || length > payload.length - offset - 4) return false;
            payload[offset] = payload[offset + 1] = payload[offset + 2] = 0;
            payload[offset + 3] = 1;
            offset += length + 4;
        }
        return true;
    }

    private static byte[] parseSpsPps(byte[] payload) {
        if (payload.length < 13) throw new IllegalArgumentException("Truncated AVC configuration");

        ByteBuffer buf = ByteBuffer.wrap(payload);
        buf.position(6); // Skip 6 bytes

        short spsLen = buf.getShort();
        if (spsLen == 0 || (spsLen & 0xFFFF) > buf.remaining() - 3) throw new IllegalArgumentException("Truncated SPS");
        byte[] sps = new byte[spsLen & 0xFFFF];
        buf.get(sps);

        buf.get(); // skip 1 byte (pps count)

        short ppsLen = buf.getShort();
        if (ppsLen == 0 || (ppsLen & 0xFFFF) > buf.remaining()) throw new IllegalArgumentException("Truncated PPS");
        byte[] pps = new byte[ppsLen & 0xFFFF];
        buf.get(pps);

        // Build Annex B format: [00 00 00 01] [SPS] [00 00 00 01] [PPS]
        byte[] spsPps = new byte[sps.length + pps.length + 8];
        spsPps[0] = 0; spsPps[1] = 0; spsPps[2] = 0; spsPps[3] = 1;
        System.arraycopy(sps, 0, spsPps, 4, sps.length);
        spsPps[sps.length + 4] = 0; spsPps[sps.length + 5] = 0;
        spsPps[sps.length + 6] = 0; spsPps[sps.length + 7] = 1;
        System.arraycopy(pps, 0, spsPps, 8 + sps.length, pps.length);

        Log.i(TAG, "SPS/PPS: sps=" + sps.length + " pps=" + pps.length);
        return spsPps;
    }
}
