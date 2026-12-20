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
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.github.serezhka.jap2lib.AirPlayBonjour;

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
    private String pendingApproval;
    private final android.content.BroadcastReceiver stateReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, Intent intent) {
            String identity = intent.getStringExtra("identity");
            if (identity != null && pendingApproval == null) {
                pendingApproval = identity;
                new androidx.appcompat.app.AlertDialog.Builder(MainActivity.this).setTitle("Allow sender?")
                        .setOnCancelListener(dialog -> pendingApproval = null)
                        .setMessage(intent.getStringExtra("address") + "\nIdentity: " + identity.substring(0, 12)
                                + "\nAfter allowing, reconnect from the sender.")
                        .setNegativeButton("Deny", (dialog, which) -> pendingApproval = null)
                        .setPositiveButton("Allow", (dialog, which) -> {
                            android.content.SharedPreferences preferences = getSharedPreferences("receiver", MODE_PRIVATE);
                            java.util.Set<String> trusted = new java.util.HashSet<>(preferences.getStringSet("trusted", java.util.Collections.emptySet()));
                            trusted.add(identity); preferences.edit().putStringSet("trusted", trusted).apply(); pendingApproval = null;
                        }).show();
            }
            if (videoWidth == 0 && intent.hasExtra("state")) statusText.setText(intent.getStringExtra("state"));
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
            if (!AirPlayService.userStopped && !AirPlayService.isRunning()) {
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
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

        VideoHolder.setVideoSizeListener((width, height) -> runOnUiThread(() -> {
            if (width == 0 || height == 0) {
                // Session torn down: back to the wallpaper and the controls
                showIdleUi();
                return;
            }
            boolean firstFrame = videoWidth == 0;
            videoWidth = width;
            videoHeight = height;
            applyVideoAspectRatio();
            statusText.setText(getString(R.string.status_connected) + " · " + width + "x" + height);
            if (firstFrame) {
                // A mirroring session just began: give the whole screen to the video
                background.setVisibility(View.GONE);

                scheduleHideControls(0);
            }
        }));

        btnToggle.setOnClickListener(v -> toggleServer());
        findViewById(R.id.btn_settings).setOnClickListener(v -> showSettings());
        AvSync.setAdjustmentMs(getSharedPreferences("receiver", MODE_PRIVATE).getInt("delay", 0));
        VideoHolder.setLowLatencyMode(getSharedPreferences("receiver", MODE_PRIVATE).getBoolean("low_latency", true));
        btnOverlay.setOnClickListener(v -> requestOverlayPermission());

        // POST_NOTIFICATIONS is deliberately not requested: the system dialog covers the
        // activity on TV, onStop then stops the service and the receiver goes offline until
        // the dialog is answered. The foreground service runs fine without it - only the
        // status notification stays hidden.

        ContextCompat.registerReceiver(this, stateReceiver,
                new android.content.IntentFilter(AirPlayService.ACTION_STATE), ContextCompat.RECEIVER_NOT_EXPORTED);
        displayIpAddress();
    }

    /**
     * Returning to the UI refreshes background discovery and retries startup after network changes.
     */
    @Override
    protected void onStart() {
        super.onStart();
        if (!AirPlayService.userStopped) {
            // Ensure the service is running and re-announce on the active LAN interface
            AirPlayService.refresh(this);
            markServerRunningUi();
        } else {
            serverRunning = AirPlayService.isRunning();
            btnToggle.setText(getString(serverRunning
                    ? R.string.btn_stop : R.string.btn_start));
            statusText.setText(getString(serverRunning
                    ? R.string.status_running : R.string.status_idle));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateOverlayButton();
        mainHandler.removeCallbacks(serviceGuard);
        mainHandler.postDelayed(serviceGuard, SERVICE_GUARD_PERIOD_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(serviceGuard);
    }

    private void displayIpAddress() {
        String name = AirPlayService.resolveServiceName(this);
        try {
            String ip = getLocalIpAddress();
            ipText.setText(name + "  ·  " + (ip != null ? ip : "no network"));
        } catch (Exception e) {
            ipText.setText(name);
        }
    }

    private String getLocalIpAddress() {
        return com.github.serezhka.jap2lib.AirPlayBonjour.localAddress();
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
        statusText.setText(serverRunning ? getString(R.string.status_running)
                : getString(R.string.status_idle));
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
        android.content.SharedPreferences preferences = getSharedPreferences("receiver", MODE_PRIVATE);
        android.widget.LinearLayout form = new android.widget.LinearLayout(this);
        form.setOrientation(android.widget.LinearLayout.VERTICAL);
        form.setPadding(32, 16, 32, 16);
        android.widget.EditText name = new android.widget.EditText(this);
        name.setHint("Receiver name"); name.setSingleLine();
        name.setText(preferences.getString("name", AirPlayService.resolveServiceName(this)));
        android.widget.EditText delay = new android.widget.EditText(this);
        delay.setHint("Video offset in audio/video sync mode (-500 to 500 ms)");
        delay.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        delay.setText(String.valueOf(preferences.getInt("delay", 0)));
        android.widget.CheckBox approval = new android.widget.CheckBox(this);
        approval.setText("Approve unfamiliar AirPlay senders on this TV");
        approval.setChecked(preferences.getBoolean("approval", false));
        android.widget.CheckBox lowLatency = new android.widget.CheckBox(this);
        lowLatency.setText("Minimum delay for screen control (disable for movie lip-sync)");
        lowLatency.setChecked(preferences.getBoolean("low_latency", true));
        form.addView(name); form.addView(lowLatency); form.addView(delay); form.addView(approval);
        new androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Receiver settings")
                .setView(form).setNegativeButton("Cancel", null)
                .setNeutralButton("Diagnostics", (d, w) -> {
                    String details = VideoHolder.diagnostics();
                    new androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Receiver diagnostics")
                            .setMessage(details).setPositiveButton("Close", null)
                            .setNeutralButton("Copy", (dialog, which) -> {
                                android.content.ClipboardManager clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Receiver diagnostics", details));
                            }).show();
                }).setPositiveButton("Save", (dialog, which) -> {
                    int milliseconds;
                    try { milliseconds = Integer.parseInt(delay.getText().toString()); }
                    catch (NumberFormatException invalid) { milliseconds = 0; }
                    milliseconds = Math.max(-500, Math.min(500, milliseconds));
                    boolean rename = !name.getText().toString().trim().equals(AirPlayService.resolveServiceName(this));
                    preferences.edit().putBoolean("low_latency", lowLatency.isChecked()).putBoolean("approval", approval.isChecked()).putString("name", name.getText().toString().trim()).putInt("delay", milliseconds).apply();
                    AvSync.setAdjustmentMs(milliseconds);
                    VideoHolder.setLowLatencyMode(lowLatency.isChecked());
                    if (rename) { stopServer(); startServer(); }
                }).show();
    }

    private void toggleServer() {
        if (!serverRunning) {
            AirPlayService.userStopped = false;
            startServer();
        } else {
            stopServer();
        }
    }

    private void startServer() {
        AirPlayService.userStopped = false;
        AirPlayService.start(this);
        markServerRunningUi();
    }

    private void markServerRunningUi() {
        serverRunning = true;
        btnToggle.setText(R.string.btn_stop);
        statusText.setText("Starting…");
        displayIpAddress();
    }

    private void stopServer() {
        AirPlayService.requestStop(this);

        serverRunning = false;
        showIdleUi();
        btnToggle.setText(R.string.btn_start);
    }

    /** Overlay permission is what lets a cast or mirror open its screen from the background. */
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
        VideoHolder.releaseSurface();
        // Nothing can reach the screen any more, so put it back in its idle state right here.
        // The release above forgets the session's geometry without a word, and a teardown that
        // arrives later finds nothing left to clear and says nothing either. Without this the
        // screen kept the last session's shape - wallpaper hidden, the surface left where the
        // video was - and coming back to it from standby or the launcher showed an empty surface
        // instead of the wallpaper, until the receiver was stopped and started by hand.
        showIdleUi();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(stateReceiver);
        VideoHolder.setVideoSizeListener(null);
        controls.removeCallbacks(hideControls);
        mainHandler.removeCallbacks(serviceGuard);
    }
}
