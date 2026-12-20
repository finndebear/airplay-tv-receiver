package com.airplay.android;

import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackSessionTest {
    @Test public void protocolsCannotOwnTheScreenTogether() {
        PlaybackSession session = new PlaybackSession();
        Object airPlay = new Object(), dlna = new Object();
        assertTrue(session.acquire(airPlay));
        assertFalse(session.acquire(dlna));
        session.release(airPlay);
        assertTrue(session.acquire(dlna));
        assertFalse(session.acquire(airPlay));
    }

    @Test public void lateTeardownCannotReleaseTheNextSession() {
        PlaybackSession session = new PlaybackSession();
        Object old = new Object(), next = new Object(), third = new Object();
        assertTrue(session.acquire(old));
        assertTrue(session.acquire(old));
        session.release(old);
        assertTrue(session.acquire(next));
        session.release(old);
        assertFalse(session.acquire(third));
        session.release(next);
        assertTrue(session.acquire(third));
    }
}
