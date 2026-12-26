package com.airplay.android.server;

import com.github.serezhka.jap2lib.AirPlay;
import java.lang.reflect.Field;
import java.util.concurrent.BlockingQueue;
import org.junit.Test;
import static org.junit.Assert.*;

public class AudioGapTest {
    private AudioReceiver receiver(int channels) {
        return new AudioReceiver(new AirPlay(), null, 44100, channels, null, null);
    }
    private BlockingQueue<?> queue(AudioReceiver receiver) throws Exception {
        Field field = AudioReceiver.class.getDeclaredField("pcmQueue");
        field.setAccessible(true);
        return (BlockingQueue<?>) field.get(receiver);
    }
    private Object value(Object frame, String name) throws Exception {
        Field field = frame.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(frame);
    }
    @Test public void shortLossPreservesSampleTimesAndNegotiatedChannelCount() throws Exception {
        AudioReceiver receiver = receiver(1);
        receiver.concealGap(2, 960);
        BlockingQueue<?> queue = queue(receiver);
        Object first = queue.remove(), second = queue.remove();
        assertEquals(0L, value(first, "rtpTime"));
        assertEquals(480L, value(second, "rtpTime"));
        assertArrayEquals(new byte[960], (byte[]) value(first, "pcm"));
        assertTrue(queue.isEmpty());
    }
    @Test public void senderSilenceNeverCreatesHundredsOfQueuedFrames() throws Exception {
        AudioReceiver receiver = receiver(2);
        receiver.concealGap(65535, 100000);
        assertTrue(queue(receiver).isEmpty());
    }
    @Test public void concealmentPreservesQueuedPcmAndRoomForTheNextRealPacket() throws Exception {
        AudioReceiver receiver = receiver(2);
        receiver.concealGap(16, 100000);
        Object first = queue(receiver).peek();
        receiver.concealGap(16, 200000);
        assertEquals(19, queue(receiver).size());
        assertSame(first, queue(receiver).peek());
    }
    @Test public void missingSampleTimesWrapAt32Bits() throws Exception {
        AudioReceiver receiver = receiver(2);
        receiver.concealGap(1, 240);
        assertEquals(0xffffff10L, value(queue(receiver).remove(), "rtpTime"));
    }
}
