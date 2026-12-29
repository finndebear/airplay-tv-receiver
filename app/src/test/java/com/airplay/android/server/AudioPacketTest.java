package com.airplay.android.server;

import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class AudioPacketTest {
    @Test public void drainedWorkersBlockUntilInputOrShutdown() throws Exception {
        for (String worker : new String[]{"playback", "decode"}) {
            boolean playback = worker.equals("playback");
            List<String> operations = new ArrayList<>();
            AudioReceiver receiver = new AudioReceiver(null, new VideoCallbackInterface() {
                public void onVideo(byte[] bytes, long pts) {}
                public void onVideoFormat(int width, int height) {}
                public void onSpsPps(byte[] bytes) {}
                public void onAudio(byte[] bytes, long rtp) { operations.add("audio"); }
                public void onAudioFormat(int rate, int channels) {}
            }, 44100, 2, null, null);
            var queue = new ArrayBlockingQueue<Object>(2) {
                boolean polled;
                @Override public Object take() {
                    operations.add("take");
                    Object frame = super.poll();
                    if (frame == null) receiver.stop();
                    return frame;
                }
                @Override public Object poll(long timeout, TimeUnit unit) {
                    operations.add("poll " + unit.toMillis(timeout));
                    if (polled) receiver.stop(); // terminate even if the worker polls forever
                    polled = true;
                    return null;
                }
            };
            String name = playback ? "pcmQueue" : "encodedQueue";
            var field = AudioReceiver.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(receiver, queue);
            if (playback) receiver.concealGap(1, 480);
            var loop = AudioReceiver.class.getDeclaredMethod(worker + "Loop");
            loop.setAccessible(true);
            loop.invoke(receiver);
            assertEquals(worker, playback ? List.of("take", "audio", "poll 220", "take")
                    : List.of("take"), operations);
        }
    }

    @Test public void malformedCopiesCannotSuppressTheValidAudioPacket() throws Exception {
        List<Integer> lengths = new ArrayList<>();
        AudioReceiver receiver = new AudioReceiver(new AirPlay() {
            @Override public void decryptAudio(byte[] data, int length) throws IOException {
                lengths.add(length);
                throw new IOException("stop before the platform decoder");
            }
        }, null, 44100, 2, null, null);
        try (DatagramSocket input = new DatagramSocket((SocketAddress) null) {
            int packet;
            @Override public void receive(DatagramPacket p) throws IOException {
                ByteBuffer data = ByteBuffer.wrap(p.getData());
                switch (packet++) {
                    case 0: // Four payload bytes, too short to decode.
                        data.putShort((short) 0x8060).putShort((short) 1).putInt(480);
                        p.setLength(16);
                        break;
                    case 1: // Resend envelope containing a non-audio RTP packet.
                        data.putInt(0x80560000).putShort((short) 0x8054).putShort((short) 2).putInt(960);
                        p.setLength(32);
                        break;
                    case 2:
                        data.putShort((short) 0x8060).putShort((short) 1).putInt(480);
                        p.setLength(28);
                        break;
                    case 3:
                        data.putInt(0x80560000).putShort((short) 0x80e0).putShort((short) 2).putInt(960);
                        p.setLength(36);
                        break;
                    default: throw new IOException("end of test stream");
                }
            }
        }) {
            var socket = AudioReceiver.class.getDeclaredField("socket");
            socket.setAccessible(true);
            socket.set(receiver, input);
            receiver.run();
        }
        assertEquals(List.of(16, 20), lengths);
    }
}
