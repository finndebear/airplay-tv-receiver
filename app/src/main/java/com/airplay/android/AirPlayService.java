package com.airplay.android;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import com.airplay.android.dlna.DlnaController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Hosts AirPlay and DLNA discovery in the background. Playback UI is opened on demand;
 * streaming acquires the Wi-Fi and CPU locks, while idle discovery holds only multicast.
 */
public class AirPlayService extends Service {

    private static final String TAG = "AirPlayService";
    private static final String CHANNEL_ID = "airplay_channel";
    private static final int NOTIFICATION_ID = 1;

    private ReceiverManager manager;
    private static volatile boolean running;
    static volatile boolean visible;
    static volatile String readiness;
    private android.media.AudioFocusRequest focusRequest;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

    public static void start(Context ctx) {
        if (ReceiverSettings.stopped(ctx) || !ReceiverSettings.canReceive(ctx)) return;
        try { ctx.startForegroundService(new Intent(ctx, AirPlayService.class)); }
        catch (IllegalStateException | SecurityException denied) {
            Log.w(TAG, "Waiting for foreground launch", denied);
        }
    }

    public static void requestStop(Context ctx) {
        ReceiverSettings.prefs(ctx).edit().putBoolean("stopped", true).apply();
        ctx.stopService(new Intent(ctx, AirPlayService.class));
    }

    public static boolean isRunning() { return running; }

    private void launchUi(Class<? extends Activity> activity, String title) {
        if (destroyed || (visible && activity == MainActivity.class)) return;
        Intent open = new Intent(this, activity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (visible || Settings.canDrawOverlays(this)) {
            try { startActivity(open); return; }
            catch (RuntimeException denied) { Log.w(TAG, "Waiting for user to open player", denied); }
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        PendingIntent content = PendingIntent.getActivity(this, activity.hashCode(), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        nm.notify(2000, new Notification.Builder(this, CHANNEL_ID).setContentTitle(title)
                .setContentText(getString(R.string.tap_to_open)).setContentIntent(content)
                .setSmallIcon(android.R.drawable.ic_media_play).setAutoCancel(true)
                .setTimeoutAfter(30000).build());
    }

    private boolean approve(String identity, String address) {
        android.content.SharedPreferences prefs = ReceiverSettings.prefs(this);
        if (!prefs.getBoolean("approval", false)) return true;
        if (identity == null) return false;
        if (prefs.getStringSet("trusted", java.util.Collections.emptySet()).contains(identity)) return true;
        if (Approval.offer(identity, address)) {
            sendBroadcast(new Intent(ACTION_STATE).setPackage(getPackageName()));
            launchUi(MainActivity.class, getString(R.string.allow_sender));
        }
        return false;
    }

    private void updateFocus() {
        boolean needed;
        synchronized (this) { needed = !destroyed && (audioActive || dlnaActive); }
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        if (audio == null) return;
        if (!needed && focusRequest != null) {
            audio.abandonAudioFocusRequest(focusRequest);
            focusRequest = null;
            applyFocus(1f);
        } else if (needed && focusRequest == null) {
            focusRequest = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
                    .setOnAudioFocusChangeListener(change -> {
                        if (focusRequest == null || destroyed) return;
                        applyFocus(change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                                ? 0.2f : change < 0 ? 0f : 1f);
                    }).build();
            int result = audio.requestAudioFocus(focusRequest);
            applyFocus(result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? 1f : 0f);
        }
    }

    private void applyFocus(float gain) {
        AudioOutput.focus(gain);
        if (BuildConfig.DLNA) DlnaController.get().focus(gain);
    }

    public static final String ACTION_STATE = "com.airplay.android.STATE";
    private volatile boolean destroyed;

    private void reportState(String state) {
        if (destroyed) return;
        readiness = state;
        updateNotification(state);
        sendBroadcast(new Intent(ACTION_STATE).setPackage(getPackageName()).putExtra("state", state));
    }

    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private boolean videoActive, audioActive, dlnaActive;
    private synchronized void mediaState(boolean video, boolean active) {
        if (video) videoActive = active; else audioActive = active;
        updateMediaLocks();
    }
    private synchronized void dlnaState(boolean active) {
        dlnaActive = active;
        updateMediaLocks();
    }
    private synchronized void updateMediaLocks() {
        main.post(this::updateFocus);
        boolean active = !destroyed && (videoActive || audioActive || dlnaActive);
        if (wifiLock != null) {
            if (active && !wifiLock.isHeld()) wifiLock.acquire();
            else if (!active && wifiLock.isHeld()) wifiLock.release();
        }
        if (wakeLock != null) {
            if (active && !wakeLock.isHeld()) wakeLock.acquire();
            else if (!active && wakeLock.isHeld()) wakeLock.release();
        }
    }
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback networkCallback;
    /** Fires when the set wakes from standby; see {@link #registerWakeReceiver()}. */
    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                requestRefresh();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        manager = new ReceiverManager(this, new VideoCallback(), this::reportState);
        if (BuildConfig.DLNA) DlnaController.get().setHost(new DlnaController.Host() {
            @Override public void active(boolean active) { dlnaState(active); }
            @Override public boolean approve(String address) {
                return AirPlayService.this.approve("DLNA " + address, address);
            }
            @Override public void launch(String title) {
                launchUi(com.airplay.android.dlna.DlnaPlayerActivity.class,
                        title.isEmpty() ? getString(R.string.dlna_playing) : title);
            }
        });
        registerNetworkCallback();
        registerWakeReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!ReceiverSettings.canReceive(this) || ReceiverSettings.stopped(this)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification(
                readiness == null ? getString(R.string.starting) : readiness));
        running = true;
        acquireLocks();
        requestRefresh();
        return START_STICKY;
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
        if (!custom.trim().isEmpty()) return ReceiverSettings.name(custom);
        return ReceiverSettings.name(resolveBaseName(context) + " " + context.getString(R.string.airplay_name_suffix));
    }

    /** Base name shared with the DLNA friendly name. */
    static String resolveBaseName(Context context) {
        String custom = context.getSharedPreferences("receiver", MODE_PRIVATE).getString("name", "");
        if (!custom.trim().isEmpty()) return ReceiverSettings.name(custom);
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
        return deviceName.trim();
    }

    /**
     * A stand-in MAC address, derived so it stays the same across restarts but differs between
     * installs. iOS pairs the {@code _airplay} and {@code _raop} records of one receiver by this
     * id, so the value that used to be hardcoded made two devices look like a single one.
     */
    static String resolveDeviceId(Context context) {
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

    private void registerNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                onNetworkChanged();
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                onNetworkChanged();
            }
            @Override
            public void onLost(Network network) {
                onNetworkChanged();
            }
        };
        try {
            cm.registerDefaultNetworkCallback(cb);
            networkCallback = cb;
        } catch (Exception e) {
            Log.w(TAG, "Could not register network callback", e);
        }
    }

    private void unregisterNetworkCallback() {
        if (networkCallback == null) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
        }
        networkCallback = null;
    }

    private void registerWakeReceiver() {
        // Screen on is the set waking from standby, and the only moment the receiver hears of it
        // by itself: Wi-Fi often stays on through standby, so the network stays silent, and a
        // sender looking for the set should not have to wait for somebody to open this app.
        try {
            registerReceiver(wakeReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
        } catch (Exception e) {
            Log.w(TAG, "Could not register for screen on", e);
        }
    }

    private void unregisterWakeReceiver() {
        try {
            unregisterReceiver(wakeReceiver);
        } catch (Exception ignored) {
        }
    }

    private void onNetworkChanged() {
        requestRefresh();
    }

    private void requestRefresh() {
        if (!destroyed) manager.refresh();
    }

    static String resolveDlnaUuid(String deviceId) {
        StringBuilder hex = new StringBuilder();
        while (hex.length() < 32) {
            hex.append(deviceId);
        }
        String full = hex.substring(0, 32);
        return String.format("%s-%s-%s-%s-%s",
                full.substring(0, 8), full.substring(8, 12), full.substring(12, 16),
                full.substring(16, 20), full.substring(20, 32));
    }

    private void acquireLocks() {
        if (multicastLock != null) return;
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            if (multicastLock == null) {
                // mDNS is multicast: without this lock the Wi-Fi stack drops the packets
                multicastLock = wifi.createMulticastLock("airplay_mdns");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();

            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airplay_wifi");
            wifiLock.setReferenceCounted(false);
        }

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && wakeLock == null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airplay:receiver");
            wakeLock.setReferenceCounted(false);
        }
        updateMediaLocks();
        Log.i(TAG, "Locks acquired (multicast/wifi/wake)");
    }

    private synchronized void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        multicastLock = null;
        wifiLock = null;
        wakeLock = null;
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

    public void onDestroy() {
        super.onDestroy();
        destroyed = true;
        running = false;
        readiness = null;
        if (BuildConfig.DLNA) DlnaController.get().setHost(null);
        main.removeCallbacksAndMessages(null);
        updateFocus();
        getSystemService(NotificationManager.class).cancel(2000);
        unregisterNetworkCallback();
        unregisterWakeReceiver();
        manager.close();
        releaseLocks();
        Log.i(TAG, "AirPlay service destroyed");
    }

    @Override
    protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        writer.println("receiver_state=" + readiness);
        VideoHolder.dump(writer);
        AudioOutput.dump(writer);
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
            return approve(identity, address);
        }

        @Override
        public void onVideo(byte[] video, long ptsUs) {
            VideoHolder.onVideoData(video, ptsUs);
        }

        @Override
        public void onVideoFormat(int width, int height) {
            Log.i("AirPlayService", "Video format: " + width + "x" + height);
            mediaState(true, true);
            // A mirror session produces frames whether or not the UI is up; if the sender
            // started while the app was buried, pull the main screen forward (overlay
            // permission) or offer a notification to open it
            launchUi(MainActivity.class, getString(R.string.status_connected));
            VideoHolder.onVideoFormat(width, height);
        }

        @Override
        public void onAudio(byte[] audio, long rtpTime) {
            AudioOutput.write(audio, rtpTime);
        }

        @Override
        public void onAudioFormat(int sampleRate, int channels) {
            mediaState(false, true);
            AudioOutput.format(sampleRate, channels);
        }

        @Override
        public void onSpsPps(byte[] spsPps) {
            VideoHolder.onSpsPpsData(spsPps);
        }
    }
}
