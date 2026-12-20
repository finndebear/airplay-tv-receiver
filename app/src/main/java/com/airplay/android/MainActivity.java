package com.airplay.android;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends AppCompatActivity implements SurfaceHolder.Callback {

    private static final String TAG = "MainActivity";
    /** How long the overlay stays visible after the remote is used, in ms. */
    private static final long CONTROLS_TIMEOUT_MS = 6000;

    private FrameLayout root;
    private SurfaceView surfaceView;
    /** Black idle cover, hidden while video is playing. */
    private View background;
    private LinearLayout controls;
    private Button btnToggle;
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
    /** Set when the user stops the server by hand, so returning to the app does not restart it. */
    private boolean userStopped = false;
    private int videoWidth;
    private int videoHeight;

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
        statusText = findViewById(R.id.status_text);
        ipText = findViewById(R.id.ip_text);


        surfaceView.getHolder().addCallback(this);

        // Keep the letterbox up to date when the window itself changes size
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyVideoAspectRatio());

        VideoHolder.setVideoSizeListener((width, height) -> runOnUiThread(() -> {
            if (width == 0 || height == 0) {
                // Session torn down: back to the wallpaper and the controls
                videoWidth = 0;
                videoHeight = 0;

                background.setVisibility(View.VISIBLE);
                controls.removeCallbacks(hideControls);
                controls.setVisibility(View.VISIBLE);
                statusText.setText(serverRunning ? getString(R.string.status_running)
                        : getString(R.string.status_idle));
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
        }

        ContextCompat.registerReceiver(this, stateReceiver,
                new android.content.IntentFilter(AirPlayService.ACTION_STATE), ContextCompat.RECEIVER_NOT_EXPORTED);
        displayIpAddress();
    }

    /**
     * The receiver is tied to the UI being on screen: mirroring can only be decoded into this
     * Activity's Surface, so the device advertises itself exactly while the app is visible.
     */
    @Override
    protected void onStart() {
        super.onStart();
        if (!userStopped) {
            startServer();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        Log.i(TAG, "Activity no longer visible, stopping the receiver");
        stopServer();
        userStopped = false;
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
     * Sizes the surface so the decoded picture keeps its own aspect ratio inside the
     * window (letterbox), and hangs the frame round it. Without this the codec stretches
     * every frame to the full screen, so any resolution change on the sender shows up as a
     * distorted image.
     *
     * <p>The picture is given the window less the width of the moulding, so the frame ends up
     * flush with the top and bottom of the screen and the wallpaper shows down the sides of it.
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
        approval.setText("Approve unfamiliar senders on this TV");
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
            userStopped = false;
            startServer();
        } else {
            userStopped = true;
            stopServer();
        }
    }

    private void startServer() {
        Intent intent = new Intent(this, AirPlayService.class);
        startForegroundService(intent);

        serverRunning = true;
        btnToggle.setText(R.string.btn_stop);
        statusText.setText("Starting…");
        displayIpAddress();
    }

    private void stopServer() {
        // stopService (rather than a command Intent) also works while the Activity is being
        // torn down, when starting a service would be treated as a background start
        stopService(new Intent(this, AirPlayService.class));

        serverRunning = false;
        videoWidth = 0;
        videoHeight = 0;
        btnToggle.setText(R.string.btn_start);
        statusText.setText(R.string.status_idle);
        controls.setVisibility(View.VISIBLE);

        background.setVisibility(View.VISIBLE);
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
        VideoHolder.release();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(stateReceiver);
        VideoHolder.setVideoSizeListener(null);
        controls.removeCallbacks(hideControls);
    }
}
