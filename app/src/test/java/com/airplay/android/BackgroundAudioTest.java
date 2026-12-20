package com.airplay.android;

import java.lang.reflect.Field;
import org.junit.Test;
import static org.junit.Assert.*;

public class BackgroundAudioTest {
    private static class Player extends AudioPlayer {
        boolean released;
        @Override public synchronized void release() { released = true; }
    }

    @Test public void closingTheUiPreservesAudioUntilTheSessionEnds() throws Exception {
        Field audio = VideoHolder.class.getDeclaredField("sAudioPlayer");
        audio.setAccessible(true);
        Player player = new Player();
        audio.set(null, player);
        try {
            VideoHolder.releaseSurface();
            assertSame(player, audio.get(null));
            assertFalse(player.released);
            VideoHolder.release();
            assertNull(audio.get(null));
            assertTrue(player.released);
        } finally { VideoHolder.release(); }
    }
}
