package com.airplay.android.server;

import static org.junit.Assert.*;
import com.airplay.android.AudioOutput;
import com.github.serezhka.jap2lib.AirPlay;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class TransportRecoveryTest {
    @Test public void occupiedPortUsesNegotiatedPortAndEofNotifiesOnce() throws Exception {
        InetAddress local = InetAddress.getLoopbackAddress();
        try (ServerSocket busy = new ServerSocket(0, 1, local)) {
            MirroringReceiver receiver = new MirroringReceiver(busy.getLocalPort(), new AirPlay(), null, local, local);
            CountDownLatch ended = new CountDownLatch(1);
            receiver.onEnded(ended::countDown);
            receiver.open();
            try {
                assertNotEquals(busy.getLocalPort(), receiver.dataPort());
                new Thread(receiver).start();
                try (Socket client = new Socket(local, receiver.dataPort())) {
                    client.shutdownOutput();
                    assertTrue(ended.await(3, TimeUnit.SECONDS));
                }
            } finally { receiver.stop(); }
        }
    }

    @Test public void flushKeepsMuteAndTeardownResetsIt() {
        AudioReceiver receiver = new AudioReceiver(new AirPlay(), null, 44100, 2, null, null);
        AudioOutput.volume(0);
        try {
            receiver.flush();
            assertTrue(output().contains("audio_gain=0.0"));
        } finally {
            receiver.stop();
            receiver.stop();
            AudioOutput.end();
        }
        assertTrue(output().contains("audio_gain=1.0"));
    }

    @Test public void delayedAacInputDrainsOutputAndKeepsThePendingPacket() {
        long[] now = {0};
        int[] drained = {0};
        AudioReceiver.CodecInput busy = new AudioReceiver.CodecInput() {
            public int dequeue(long timeoutUs) {
                now[0] += timeoutUs * 1000;
                return now[0] >= 24_000_000L ? 3 : -1;
            }
            public void drainOutput() { drained[0]++; }
        };
        assertEquals(3, AudioReceiver.awaitInput(busy, () -> now[0], 0));
        assertEquals(16, drained[0]);
    }

    @Test public void permanentlyStalledAacInputStopsWithinTheBudget() {
        long[] now = {0};
        AudioReceiver.CodecInput stalled = new AudioReceiver.CodecInput() {
            public int dequeue(long timeoutUs) { now[0] += timeoutUs * 1000; return -1; }
            public void drainOutput() {}
        };
        assertThrows(IllegalStateException.class, () -> AudioReceiver.awaitInput(stalled, () -> now[0], 0));
        assertTrue(now[0] >= 100_000_000L && now[0] <= 101_500_000L);
    }

    private String output() {
        StringWriter writer = new StringWriter();
        AudioOutput.dump(new PrintWriter(writer));
        return writer.toString();
    }
}
