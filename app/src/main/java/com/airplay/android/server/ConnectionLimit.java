package com.airplay.android.server;

import io.netty.channel.Channel;
import java.util.concurrent.Semaphore;

/** Bound live channels before allocating per-client protocol state. */
public final class ConnectionLimit {
    private final Semaphore permits;
    public ConnectionLimit(int limit) { permits = new Semaphore(limit); }
    public boolean admit(Channel channel) {
        if (!permits.tryAcquire()) {
            channel.close();
            return false;
        }
        channel.closeFuture().addListener(future -> permits.release());
        return true;
    }
}
