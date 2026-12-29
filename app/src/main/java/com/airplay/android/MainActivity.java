package com.airplay.android;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;


public class MainActivity extends AppCompatActivity implements SurfaceHolder.Callback {

    private static final String TAG = "MainActivity";
    /** How long the overlay stays visible after the remote is used, in ms. */
    private static final long CONTROLS_TIMEOUT_MS = 6000;
    /** Vendor TVs stop the service on their own (dream/screensaver churn); re-check at this rate. */
    private static final long SERVICE_GUARD_PERIOD_MS = 4000;

    private FrameLayout root;
    private SurfaceView surfaceView;
    /** Black idle cover, hidden while video is playing. */
    private View background;
    private LinearLayout controls;
    private Button btnToggle;
    private Button btnOverlay;
    private TextView statusText;
    private TextView ipText;
    private boolean serverRunning = false;
    private androidx.appcompat.app.AlertDialog approvalDialog;
    private Approval shownApproval;

    private void showApproval() {
        if (!serverRunning || !AirPlayService.visible || isDestroyed()) return;
        Approval pending = Approval.current();
        // The handler's uptime clock pauses during sleep. The offer's expiry does not.
        if (approvalDialog != null) {
            if (pending == shownApproval) return;
            approvalDialog.dismiss();
        }
        if (pending == null) return;
        shownApproval = pending;
        String id = pending.identity;
        approvalDialog = new androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.allow_sender)
                .setMessage(getString(R.string.approve_details, pending.address, id.substring(0, Math.min(12, id.length()))))
                .setOnCancelListener(dialog -> Approval.consume(pending))
                .setNegativeButton(R.string.deny, (dialog, which) -> Approval.consume(pending))
                .setPositiveButton(R.string.allow, (dialog, which) -> {
                    if (!Approval.consume(pending)) return;
                    android.content.SharedPreferences prefs = ReceiverSettings.prefs(this);
                    java.util.Set<String> trusted = new java.util.HashSet<>(prefs.getStringSet("trusted", java.util.Collections.emptySet()));
                    trusted.add(id);
                    prefs.edit().putStringSet("trusted", trusted).apply();
                }).show();
        androidx.appcompat.app.AlertDialog prompt = approvalDialog;
        Runnable dismiss = prompt::dismiss;
        prompt.setOnDismissListener(dialog -> {
            mainHandler.removeCallbacks(dismiss);
            if (approvalDialog == prompt) {
                approvalDialog = null;
                shownApproval = null;
            }
        });
        mainHandler.postDelayed(dismiss, Math.max(0, pending.expires - android.os.SystemClock.elapsedRealtime()));
    }

    private final android.content.BroadcastReceiver stateReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, Intent intent) {
            showApproval();
            if (!serverRunning || !intent.hasExtra("state")) return;
            updateStatus();
            displayIpAddress();
        }
    };
    private int videoWidth;
    private int videoHeight;

    private final android.os.Handler mainHandler = new android.os.Handler(
            android.os.Looper.getMainLooper());

    private final Runnable serviceGuard = new Runnable() {
        @Override
        public void run() {
            if (!ReceiverSettings.stopped(MainActivity.this) && ReceiverSettings.canReceive(MainActivity.this) && !AirPlayService.isRunning()) {
                Log.w(TAG, "Receiver died on its own, restarting the service");
                startServer();
            }
            mainHandler.postDelayed(this, SERVICE_GUARD_PERIOD_MS);
        }
    };

    private final Runnable hideControls = new Runnable() {
        @Override
        public void run() {
            // Only get out of the way once there is actually a picture to look at
            if (videoWidth > 0) {
                controls.setVisibility(View.GONE);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TvWindow.apply(this);
        setContentView(R.layout.activity_main);

        root = findViewById(R.id.root);
        surfaceView = findViewById(R.id.surface_view);
        background = findViewById(R.id.background);
        controls = findViewById(R.id.controls);
        btnToggle = findViewById(R.id.btn_toggle);
        btnOverlay = findViewById(R.id.btn_overlay);
        statusText = findViewById(R.id.status_text);
        ipText = findViewById(R.id.ip_text);


        surfaceView.getHolder().addCallback(this);

        // Keep the letterbox up to date when the window itself changes size
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyVideoAspectRatio());

        sizeListener = (width, height) -> runOnUiThread(() -> {
            if (isDestroyed()) return;
            if (width == 0 || height == 0) {
                // Session torn down: show the controls
                showIdleUi();
                return;
            }
            boolean firstFrame = videoWidth == 0;
            videoWidth = width;
            videoHeight = height;
            applyVideoAspectRatio();
            statusText.setText(getString(R.string.connected_size, width, height));
            if (firstFrame) {
                // A mirroring session just began: give the whole screen to the video
                background.setVisibility(View.GONE);

                scheduleHideControls(0);
            }
        });
        VideoHolder.setVideoSizeListener(sizeListener);

        btnToggle.setOnClickListener(v -> toggleServer());
        findViewById(R.id.btn_settings).setOnClickListener(v -> showSettings());
        AvSync.setAdjustmentMs(getSharedPreferences("receiver", MODE_PRIVATE).getInt("delay", 0));
        VideoHolder.setLowLatencyMode(getSharedPreferences("receiver", MODE_PRIVATE).getBoolean("low_latency", true));
        btnOverlay.setOnClickListener(v -> requestOverlayPermission());

        ContextCompat.registerReceiver(this, stateReceiver,
                new android.content.IntentFilter(AirPlayService.ACTION_STATE), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    /**
     * Returning to the UI refreshes background discovery and retries startup after network changes.
     */
    @Override
    protected void onStart() {
        super.onStart();
        AirPlayService.visible = true;
        if (!ReceiverSettings.canReceive(this)) {
            displayIpAddress();
            statusText.setText(R.string.need_lan);
            if (!ReceiverSettings.prefs(this).getBoolean("asked_lan", false)) requestLan();
            return;
        }
        if (!ReceiverSettings.stopped(this)) {
            // Ensure the service is running and re-announce on the active LAN interface
            AirPlayService.start(this);
            markServerRunningUi();
        } else {
            serverRunning = false;
            btnToggle.setText(R.string.btn_start);
            updateStatus();
            displayIpAddress();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        showApproval();
        updateOverlayButton();
        mainHandler.removeCallbacks(serviceGuard);
        mainHandler.postDelayed(serviceGuard, SERVICE_GUARD_PERIOD_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(serviceGuard);
    }

    @Override protected void onStop() {
        AirPlayService.visible = false;
        super.onStop();
    }

    private void requestLan() {
        ReceiverSettings.prefs(this).edit().putBoolean("asked_lan", true).apply();
        requestPermissions(new String[]{"android.permission.ACCESS_LOCAL_NETWORK"}, 71);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == 71 && ReceiverSettings.canReceive(this) && !ReceiverSettings.stopped(this)) startServer();
    }

    private void displayIpAddress() {
        String name = AirPlayService.resolveServiceName(this);
        try {
            if (!ReceiverSettings.canReceive(this)) { ipText.setText(name); return; }
            String ip = ReceiverManager.lan(this).getHostAddress();
            ipText.setText(getString(R.string.receiver_ip, name, ip));
        } catch (Exception e) {
            ipText.setText(name);
        }
    }

    /**
     * Covers the old surface with black and restores the idle controls after a session or standby.
     */
    private void showIdleUi() {
        videoWidth = 0;
        videoHeight = 0;
        background.setVisibility(View.VISIBLE);
        controls.removeCallbacks(hideControls);
        controls.setVisibility(View.VISIBLE);
        updateStatus();
    }

    private void updateStatus() {
        if (videoWidth != 0) return;
        String state = AirPlayService.readiness;
        if (!ReceiverSettings.canReceive(this)) statusText.setText(R.string.need_lan);
        else if (!serverRunning) statusText.setText(R.string.status_idle);
        else statusText.setText(state == null ? getString(R.string.starting) : state);
    }

    /**
     * Fits the decoded picture inside the window with black letterboxing.
     */
    private void applyVideoAspectRatio() {
        if (videoWidth <= 0 || videoHeight <= 0) return;

        int containerWidth = root.getWidth();
        int containerHeight = root.getHeight();
        if (containerWidth <= 0 || containerHeight <= 0) return;

        int[] size = VideoGeometry.fit(videoWidth, videoHeight, containerWidth, containerHeight);
        int width = size[0], height = size[1];

        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (params.width != width || params.height != height) {
            params.width = width;
            params.height = height;
            surfaceView.setLayoutParams(params);
            Log.i(TAG, "Video " + videoWidth + "x" + videoHeight + " letterboxed to "
                    + width + "x" + height);
        }


    }

    /** Brings the overlay back, then hides it again after a while. */
    private void revealControls() {
        controls.setVisibility(View.VISIBLE);
        btnToggle.requestFocus();
        scheduleHideControls(CONTROLS_TIMEOUT_MS);
    }

    private void scheduleHideControls(long delayMs) {
        controls.removeCallbacks(hideControls);
        controls.postDelayed(hideControls, delayMs);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN
                || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_MUTE) return super.dispatchKeyEvent(event);
        // Any remote key press brings the status/stop overlay back
        if (event.getAction() == KeyEvent.ACTION_DOWN && controls.getVisibility() != View.VISIBLE) {
            revealControls();
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            scheduleHideControls(CONTROLS_TIMEOUT_MS);
        }
        return super.dispatchKeyEvent(event);
    }

    private void requestOverlayPermission() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            // Some TV builds only offer the global list
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            revealControls();
        }
        return super.onTouchEvent(event);
    }

    private void showSettings() {
        android.content.SharedPreferences preferences = ReceiverSettings.prefs(this);
        android.widget.LinearLayout form = new android.widget.LinearLayout(this);
        form.setOrientation(android.widget.LinearLayout.VERTICAL);
        form.setPadding(32, 16, 32, 16);
        android.widget.EditText name = new android.widget.EditText(this);
        name.setHint(R.string.name_hint); name.setSingleLine();
        name.setText(preferences.getString("name", AirPlayService.resolveServiceName(this)));
        android.widget.EditText delay = new android.widget.EditText(this);
        delay.setHint(R.string.delay_hint);
        delay.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        delay.setText(String.valueOf(preferences.getInt("delay", 0)));
        android.widget.CheckBox approval = new android.widget.CheckBox(this);
        approval.setText(R.string.approval_hint);
        approval.setChecked(preferences.getBoolean("approval", false));
        android.widget.CheckBox lowLatency = new android.widget.CheckBox(this);
        lowLatency.setText(R.string.delay_mode);
        lowLatency.setChecked(preferences.getBoolean("low_latency", true));
        int textColor = name.getCurrentTextColor();
        lowLatency.setTextColor(textColor);
        approval.setTextColor(textColor);
        form.addView(name); form.addView(lowLatency); form.addView(delay); form.addView(approval);
        android.widget.CheckBox boot = new android.widget.CheckBox(this);
        boot.setText(R.string.start_boot);
        boot.setTextColor(textColor);
        boot.setChecked(preferences.getBoolean("boot", true));
        form.addView(boot);
        Button devices = new Button(this);
        devices.setText(R.string.trusted_devices);
        devices.setOnClickListener(v -> {
            String[] ids = preferences.getStringSet("trusted", java.util.Collections.emptySet()).toArray(new String[0]);
            new androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.forget_device)
                    .setItems(ids, (dialog, i) -> {
                        java.util.Set<String> keep = new java.util.HashSet<>(preferences.getStringSet("trusted", java.util.Collections.emptySet()));
                        keep.remove(ids[i]);
                        preferences.edit().putStringSet("trusted", keep).apply();
                    }).setNegativeButton(R.string.cancel, null).show();
        });
        form.addView(devices);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Button notify = new Button(this);
            notify.setText(R.string.notifications);
            notify.setOnClickListener(v -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 72));
            form.addView(notify);
        }
        if (AirPlayService.readiness != null && AirPlayService.readiness.contains(getString(R.string.identity_error))) {
            Button reset = new Button(this);
            reset.setText(R.string.reset_identity);
            reset.setOnClickListener(v -> new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setMessage(R.string.confirm_identity)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.reset_identity, (dialog, which) -> {
                        java.io.File file = new java.io.File(getFilesDir(), "airplay-identity");
                        if (!file.exists() || file.renameTo(new java.io.File(getFilesDir(), "airplay-identity.invalid"))) {
                            preferences.edit().remove("trusted").apply();
                            AirPlayService.start(this);
                        }
                    }).show());
            form.addView(reset);
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(form);
        new androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.receiver_settings)
                .setView(scroll).setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.diagnostics, (d, w) -> {
                    String details = VideoHolder.diagnostics();
                    new androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.receiver_diagnostics)
                            .setNegativeButton(R.string.reset_stats, (dialog, which) -> VideoHolder.resetMeasurements())
                            .setMessage(details).setPositiveButton(R.string.close, null)
                            .setNeutralButton(R.string.copy, (dialog, which) -> {
                                android.content.ClipboardManager clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.receiver_diagnostics), details));
                            }).show();
                }).setPositiveButton(R.string.save, (dialog, which) -> {
                    int milliseconds = ReceiverSettings.delay(delay.getText().toString());
                    String label = ReceiverSettings.name(name.getText().toString());
                    boolean rename = !label.equals(AirPlayService.resolveServiceName(this));
                    preferences.edit().putBoolean("low_latency", lowLatency.isChecked())
                            .putBoolean("approval", approval.isChecked()).putBoolean("boot", boot.isChecked())
                            .putString("name", label).putInt("delay", milliseconds).apply();
                    AvSync.setAdjustmentMs(milliseconds);
                    VideoHolder.setLowLatencyMode(lowLatency.isChecked());
                    if (rename && serverRunning) AirPlayService.start(this);
                }).show();
    }

    private void toggleServer() {
        if (!serverRunning) {
            startServer();
        } else {
            stopServer();
        }
    }

    private void startServer() {
        ReceiverSettings.prefs(this).edit().putBoolean("stopped", false).apply();
        if (!ReceiverSettings.canReceive(this)) { requestLan(); return; }
        AirPlayService.start(this);
        markServerRunningUi();
    }

    private void markServerRunningUi() {
        serverRunning = true;
        btnToggle.setText(R.string.btn_stop);
        updateStatus();
        displayIpAddress();
    }

    private VideoHolder.VideoSizeListener sizeListener;

    private void stopServer() {
        AirPlayService.requestStop(this);

        serverRunning = false;
        showIdleUi();
        btnToggle.setText(R.string.btn_start);
    }

    /** Overlay permission is what lets a mirror session open its screen from the background. */
    private void updateOverlayButton() {
        boolean granted = Settings.canDrawOverlays(this);
        btnOverlay.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "Surface created");
        VideoHolder.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "Surface changed: " + width + "x" + height);
        VideoHolder.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "Surface destroyed");
        VideoHolder.releaseSurface(holder.getSurface());
        showIdleUi();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (approvalDialog != null) approvalDialog.dismiss();
        unregisterReceiver(stateReceiver);
        VideoHolder.clearVideoSizeListener(sizeListener);
        controls.removeCallbacks(hideControls);
        mainHandler.removeCallbacksAndMessages(null);
    }
}
