package com.airplay.android;

import android.os.SystemClock;

/** Keep a single outstanding prompt across activity transitions. */
final class Approval {
    private static Approval pending;
    final String identity, address;
    final long expires = SystemClock.elapsedRealtime() + 30000;

    private Approval(String identity, String address) {
        this.identity = identity;
        this.address = address;
    }
    static synchronized boolean offer(String identity, String address) {
        if (current() != null) return false;
        pending = new Approval(identity, address);
        return true;
    }
    static synchronized Approval current() {
        if (pending != null && pending.expires <= SystemClock.elapsedRealtime()) pending = null;
        return pending;
    }
    synchronized static boolean consume(Approval prompt) {
        if (current() != prompt) return false;
        pending = null;
        return true;
    }
}
