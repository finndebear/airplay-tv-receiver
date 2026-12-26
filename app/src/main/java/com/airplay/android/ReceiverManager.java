package com.airplay.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.util.Log;
import com.airplay.android.dlna.DlnaController;
import com.airplay.android.dlna.DlnaRenderer;
import com.airplay.android.server.AirPlayServer;
import com.github.serezhka.jap2lib.AirPlay;
import com.github.serezhka.jap2lib.AirPlayBonjour;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Only the lifecycle executor owns servers. A new Service queues behind the previous close. */
final class ReceiverManager {
    private static final ScheduledThreadPoolExecutor WORK = new ScheduledThreadPoolExecutor(1);
    static { WORK.setRemoveOnCancelPolicy(true); }
    private final Context app;
    private final VideoCallbackInterface callback;
    private final java.util.function.Consumer<String> status;
    private AirPlayServer air;
    private DlnaRenderer dlna;
    private InetAddress address;
    private String name;
    private ScheduledFuture<?> pending;
    private volatile boolean closed;
    private long lastAnnouncement;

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
        pending = WORK.schedule(this::update, 250, TimeUnit.MILLISECONDS);
    }

    private synchronized void retry() {
        if (!closed && pending == null) pending = WORK.schedule(this::update, 15, TimeUnit.SECONDS);
    }

    private void update() {
        synchronized (this) { pending = null; }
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
        String id = AirPlayService.resolveDeviceId(app);
        boolean identityOk = true;
        if (air == null) {
            try { AirPlay.initializeIdentity(app.getFilesDir(), label); }
            catch (Exception failure) {
                identityOk = false;
                Log.e("Receiver", "Receiver identity unavailable", failure);
            }
            if (identityOk) {
                try {
                    AirPlayServer server = new AirPlayServer(name, id, 7000, 5000, callback);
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
        if (BuildConfig.DLNA) {
            if (dlna == null) {
                try {
                    DlnaRenderer renderer = new DlnaRenderer(AirPlayService.resolveBaseName(app) + " "
                            + app.getString(R.string.dlna_name_suffix), AirPlayService.resolveDlnaUuid(id));
                    renderer.start(address);
                    dlna = renderer;
                    lastAnnouncement = System.nanoTime();
                } catch (Exception | LinkageError failure) { Log.e("Receiver", "DLNA unavailable", failure); }
            } else if (System.nanoTime() - lastAnnouncement > 10_000_000_000L) {
                try { dlna.reannounce(); lastAnnouncement = System.nanoTime(); }
                catch (Exception failure) { dlna.stop(); dlna = null; }
            }
        }
        if (!closed) {
            String state = app.getString(R.string.receiver_ready,
                    identityOk ? readiness(air != null) : app.getString(R.string.identity_error),
                    BuildConfig.DLNA ? readiness(dlna != null) : app.getString(R.string.disabled));
            status.accept(state);
            if (air == null || (BuildConfig.DLNA && dlna == null)) retry();
        }
    }

    private String readiness(boolean ready) {
        return app.getString(ready ? R.string.ready : R.string.retrying);
    }

    synchronized void close() {
        closed = true;
        if (pending != null) pending.cancel(false);
        WORK.execute(this::stop);
    }

    private void stop() {
        if (dlna != null) {
            dlna.stop();
            dlna = null;
            DlnaController.get().onStopPlayback();
        }
        if (air != null) { air.stop(); air = null; }
    }
}
