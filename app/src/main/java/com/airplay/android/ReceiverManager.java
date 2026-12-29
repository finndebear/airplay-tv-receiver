package com.airplay.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.util.Log;
import com.airplay.android.server.AirPlayServer;
import com.github.serezhka.jap2lib.AirPlay;
import com.github.serezhka.jap2lib.AirPlayBonjour;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Only the lifecycle executor owns the server. A new Service queues behind the previous close. */
final class ReceiverManager {
    private static final ScheduledThreadPoolExecutor WORK = new ScheduledThreadPoolExecutor(1);
    static { WORK.setRemoveOnCancelPolicy(true); }
    private final Context app;
    private final VideoCallbackInterface callback;
    private final java.util.function.Consumer<String> status;
    private AirPlayServer air;
    private InetAddress address;
    private String name;
    private ScheduledFuture<?> pending;
    private long revision;
    private volatile boolean closed;

    ReceiverManager(Context context, VideoCallbackInterface callback, java.util.function.Consumer<String> status) {
        this.app = context.getApplicationContext();
        this.callback = callback;
        this.status = status;
    }

    static InetAddress lan(Context app) throws Exception {
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        LinkProperties properties = manager == null ? null : manager.getLinkProperties(manager.getActiveNetwork());
        if (properties != null) {
            for (LinkAddress link : properties.getLinkAddresses()) {
                InetAddress ip = link.getAddress();
                if (ip instanceof Inet4Address && !ip.isLoopbackAddress() && !ip.isLinkLocalAddress()
                        && ip.isSiteLocalAddress()) return ip;
            }
        }
        return AirPlayBonjour.primaryAddress();
    }

    synchronized void refresh() {
        if (closed) return;
        if (pending != null) pending.cancel(false);
        schedule(250);
    }

    private synchronized void retry() {
        if (!closed && pending == null) schedule(15_000);
    }

    // Called with this monitor held. cancel(false) cannot stop an already dispatched task
    // waiting for the same monitor. Only the latest request may clear the pending slot.
    private void schedule(long delayMs) {
        long request = ++revision;
        pending = WORK.schedule(() -> {
            synchronized (this) {
                if (closed || request != revision) return;
                pending = null;
            }
            update();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void update() {
        if (closed || ReceiverSettings.stopped(app) || !ReceiverSettings.canReceive(app)) return;
        InetAddress next;
        try { next = lan(app); }
        catch (Exception offline) {
            stop();
            status.accept(app.getString(R.string.no_network));
            retry();
            return;
        }
        String label = AirPlayService.resolveServiceName(app);
        if (!next.equals(address) || !label.equals(name)) stop();
        address = next;
        name = label;
        boolean identityOk = true;
        if (air == null) {
            try { AirPlay.initializeIdentity(app.getFilesDir(), label); }
            catch (Exception failure) {
                identityOk = false;
                Log.e("Receiver", "Receiver identity unavailable", failure);
            }
            if (identityOk) {
                try {
                    AirPlayServer server = new AirPlayServer(name, AirPlayService.resolveDeviceId(app),
                            7000, 5000, callback);
                    server.start(address);
                    air = server;
                } catch (Exception | LinkageError failure) { Log.e("Receiver", "AirPlay unavailable", failure); }
            }
        } else if (air.sleptSinceAdvertisingStarted()) {
            try { air.restartAdvertising(); }
            catch (Exception failure) {
                air.stop();
                air = null;
                Log.w("Receiver", "Discovery restart failed", failure);
            }
        }
        if (closed) return;
        int state = !identityOk ? R.string.identity_error : air != null ? R.string.ready : R.string.retrying;
        status.accept(app.getString(R.string.receiver_ready, app.getString(state)));
        if (air == null) retry();
    }

    synchronized void close() {
        closed = true;
        if (pending != null) pending.cancel(false);
        WORK.execute(this::stop);
    }

    private void stop() {
        if (air != null) { air.stop(); air = null; }
    }
}
