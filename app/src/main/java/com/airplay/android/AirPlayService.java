package com.airplay.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import com.airplay.android.server.AirPlayServer;
import com.github.serezhka.jap2lib.AirPlay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hosts the AirPlay receiver for as long as the app is open.
 *
 * <p>The receiver only advertises itself while the UI is around, since mirroring needs the
 * Activity's Surface to decode into. Leaving the app therefore takes the device off the
 * AirPlay list. Running as a foreground service is still worthwhile: it keeps the multicast
 * lock (mDNS), the Wi-Fi lock (power save would otherwise stall the streams) and the network
 * threads at foreground priority while a session is live.
 */
public class AirPlayService extends Service {

    private static final String TAG = "AirPlayService";
    private static final String CHANNEL_ID = "airplay_channel";
    private static final int NOTIFICATION_ID = 1;

    /**
     * Start and stop are serialised on one thread that outlives the service instance, because
     * shutting the Netty groups down takes seconds. Leaving the app and coming straight back
     * would otherwise start a new instance while the old one is still tearing the server down,
     * and the new start would be dropped as a duplicate.
     */
    private static final ExecutorService LIFECYCLE = Executors.newSingleThreadExecutor();
    private static AirPlayServer sServer;

    public static final String ACTION_STATE = "com.airplay.android.STATE";
    private android.net.ConnectivityManager connectivity;
    private volatile boolean destroyed;
    private final android.net.ConnectivityManager.NetworkCallback networkCallback =
            new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) { restartForNetwork(); }
                @Override public void onLost(android.net.Network network) { restartForNetwork(); }
                @Override public void onLinkPropertiesChanged(android.net.Network network,
                        android.net.LinkProperties properties) { restartForNetwork(); }
            };
    private String lastAddress;

    private void restartForNetwork() {
        LIFECYCLE.submit(() -> {
            if (destroyed) return;
            String address = com.github.serezhka.jap2lib.AirPlayBonjour.localAddress();
            if (java.util.Objects.equals(address, lastAddress)) return;
            lastAddress = address;
            stopServer();
            if (address != null) startServer(resolveServiceName(this), resolveDeviceId(this));
            else reportState("No local network");
        });
    }

    private void reportState(String state) {
        sendBroadcast(new Intent(ACTION_STATE).setPackage(getPackageName()).putExtra("state", state));
    }

    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private boolean videoActive, audioActive;
    private synchronized void mediaState(boolean video, boolean active) {
        if (video) videoActive = active; else audioActive = active;
        if (wifiLock == null) return;
        if (videoActive || audioActive) { if (!wifiLock.isHeld()) wifiLock.acquire(); }
        else if (wifiLock.isHeld()) wifiLock.release();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        connectivity = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connectivity != null) connectivity.registerDefaultNetworkCallback(networkCallback);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String serverName = resolveServiceName(this);
        String deviceId = resolveDeviceId(this);
        startForeground(NOTIFICATION_ID, buildNotification(serverName + " · starting"));

        lastAddress = com.github.serezhka.jap2lib.AirPlayBonjour.localAddress();
        acquireLocks();
        LIFECYCLE.submit(() -> startServer(serverName, deviceId));
        return START_NOT_STICKY;
    }

    /**
     * Builds the name broadcast over mDNS from the device's own name, so two receivers on the
     * same network stay apart. A fixed name made jmDNS fall back to "name (2)" as soon as the
     * app ran on a second device.
     *
     * <p>{@code global device_name} is what the user typed in Settings; Android TV boxes that
     * leave it empty usually still carry the Bluetooth name, and the model is the last resort.
     */
    static String resolveServiceName(Context context) {
        String custom = context.getSharedPreferences("receiver", MODE_PRIVATE).getString("name", "");
        if (!custom.trim().isEmpty()) return custom.trim();
        String deviceName = Settings.Global.getString(
                context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = Settings.Secure.getString(context.getContentResolver(), "bluetooth_name");
        }
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = Build.MODEL;
        }
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = context.getString(R.string.airplay_fallback_name);
        }
        return deviceName.trim() + " " + context.getString(R.string.airplay_name_suffix);
    }

    /**
     * A stand-in MAC address, derived so it stays the same across restarts but differs between
     * installs. iOS pairs the {@code _airplay} and {@code _raop} records of one receiver by this
     * id, so the value that used to be hardcoded made two devices look like a single one.
     */
    private static String resolveDeviceId(Context context) {
        String androidId = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ANDROID_ID);
        String seed = TextUtils.isEmpty(androidId) ? Build.FINGERPRINT : androidId;
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is guaranteed to be present", e);
        }
        byte[] mac = Arrays.copyOf(digest, 6);
        // Mark it locally administered and unicast, the shape a made-up MAC is meant to have
        mac[0] = (byte) ((mac[0] & 0xFE) | 0x02);
        StringBuilder hex = new StringBuilder(12);
        for (byte b : mac) {
            hex.append(String.format("%02X", b));
        }
        return hex.toString();
    }

    /** Runs on {@link #LIFECYCLE}. */
    private void startServer(String serverName, String deviceId) {
        if (destroyed) return;
        if (sServer != null) {
            Log.i(TAG, "Server already running, ignoring duplicate start");
            return;
        }
        try {
            // Build the Ed25519 identity keypair off to one side while mDNS comes up and the
            // sender is still finding us, so the ~0.5s it costs the first time is not spent
            // mid-handshake. The generator is shared and guarded, so a connection arriving before
            // this finishes simply waits on the same one-time build rather than starting a second.
            AirPlay.initializeIdentity(getFilesDir(), serverName);

            AirPlayServer server = new AirPlayServer(serverName, deviceId, 7000, 5000, new VideoCallback());
            server.start();
            if (destroyed) { server.stop(); return; }
            sServer = server;
            Log.i(TAG, "AirPlay server started as '" + serverName + "' (id " + deviceId + ")");
            updateNotification(serverName + " · ready");
            reportState("Ready");
        } catch (Exception | LinkageError e) {
            Log.e(TAG, "Failed to start AirPlay server", e);
            updateNotification("Failed to start, will retry on next launch");
            reportState("Unable to start receiver; check network and retry");
        }
    }

    /** Runs on {@link #LIFECYCLE}. */
    private static void stopServer() {
        if (sServer == null) return;
        sServer.stop();
        sServer = null;
        Log.i(TAG, "AirPlay server stopped");
    }

    private void acquireLocks() {
        if (multicastLock != null) return;
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            // mDNS is multicast: without this lock the Wi-Fi stack drops the packets
            multicastLock = wifi.createMulticastLock("airplay_mdns");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();

            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airplay_wifi");
            wifiLock.setReferenceCounted(false);
        }

        Log.i(TAG, "Locks acquired (multicast/wifi/wake)");
    }

    private synchronized void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        multicastLock = null;
        wifiLock = null;
    }

    /**
     * The user swiped the app away: stop advertising instead of lingering in the background.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.i(TAG, "Task removed, shutting the receiver down");
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        destroyed = true;
        if (connectivity != null) connectivity.unregisterNetworkCallback(networkCallback);
        LIFECYCLE.submit(AirPlayService::stopServer);
        releaseLocks();
        Log.i(TAG, "AirPlay service destroyed");
    }

    @Override
    protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        VideoHolder.dump(writer);
        VideoHolder.dumpAudio(writer);
        com.airplay.android.server.AudioReceiver.dump(writer);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_desc));
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(channel);
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setOngoing(true)
                .build();
    }

    private class VideoCallback implements VideoCallbackInterface {
        @Override public void onVideoStopped() { mediaState(true, false); }
        @Override public void onAudioStopped() { mediaState(false, false); }
        @Override public boolean approveSender(String identity, String address) {
            android.content.SharedPreferences preferences = getSharedPreferences("receiver", MODE_PRIVATE);
            if (!preferences.getBoolean("approval", false)) return true;
            if (identity == null) return false;
            if (preferences.getStringSet("trusted", java.util.Collections.emptySet()).contains(identity)) return true;
            sendBroadcast(new Intent(ACTION_STATE).setPackage(getPackageName())
                    .putExtra("identity", identity).putExtra("address", address));
            return false;
        }
        @Override
        public void onVideo(byte[] video, long ptsUs) {
            VideoHolder.onVideoData(video, ptsUs);
        }

        @Override
        public void onVideoFormat(int width, int height) {
            Log.i("AirPlayService", "Video format: " + width + "x" + height);
            mediaState(true, true);
            VideoHolder.onVideoFormat(width, height);
        }

        @Override
        public void onAudio(byte[] audio, long rtpTime) {
            VideoHolder.onAudioData(audio, rtpTime);
        }

        @Override
        public void onAudioFormat(int sampleRate, int channels) {
            mediaState(false, true);
            VideoHolder.setAudioFormat(sampleRate, channels);
        }

        @Override
        public void onSpsPps(byte[] spsPps) {
            VideoHolder.onSpsPpsData(spsPps);
        }
    }
}
