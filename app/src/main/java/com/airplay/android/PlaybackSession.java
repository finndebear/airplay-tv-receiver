package com.airplay.android;

/** One playback owner across AirPlay connections and the DLNA player. */
public final class PlaybackSession {
    private static final PlaybackSession INSTANCE = new PlaybackSession();
    private Object owner;

    public static PlaybackSession get() { return INSTANCE; }

    public synchronized boolean availableTo(Object candidate) {
        return owner == null || owner == candidate;
    }

    public synchronized boolean acquire(Object candidate) {
        if (candidate == null) throw new IllegalArgumentException("Missing session owner");
        if (owner != null && owner != candidate) return false;
        owner = candidate;
        return true;
    }

    public synchronized void release(Object candidate) {
        if (owner == candidate) owner = null;
    }
}
