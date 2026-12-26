package com.airplay.android;

import java.lang.reflect.Field;
import org.junit.Test;
import static org.junit.Assert.*;

public class BackgroundAudioTest {
    private static class Player extends AudioPlayer {
        Player() { super(44100, 2, null, System::nanoTime); }
        boolean released;
        @Override public synchronized void release() { released = true; }
    }

    @Test public void closingTheUiPreservesAudioUntilTheSessionEnds() throws Exception {
        Field audio = AudioOutput.class.getDeclaredField("player");
        audio.setAccessible(true);
        Player player = new Player();
        audio.set(null, player);
        try {
            VideoHolder.releaseSurface(null);
            assertSame(player, audio.get(null));
            assertFalse(player.released);
            AudioOutput.end();
            assertNull(audio.get(null));
            assertTrue(player.released);
        } finally { AudioOutput.end(); }
    }
}
