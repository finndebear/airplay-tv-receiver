package com.airplay.android.dlna;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.airplay.android.R;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.interfaces.IVLCVout;
import org.videolan.libvlc.MediaPlayer;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Fullscreen playback of a DLNA-cast URL through libVLC, which decodes the formats the
 * platform player gives up on (AVI/XviD above all - the whole reason this player exists).
 *
 * <p>Commands come in from {@link DlnaController} (control-point SOAP calls) and from the
 * remote: OK pauses, left/right seek, up/down volume, back stops.
 */
public class DlnaPlayerActivity extends Activity implements DlnaController.Player {

    private static final String TAG = "DlnaPlayer";
    private static final long SEEK_STEP_MS = 30_000;
    /** Progress is pushed to the controller at this rate for GetPositionInfo polls. */
    private static final long PROGRESS_PERIOD_MS = 1000;

    private final Handler main = new Handler(Looper.getMainLooper());

    private SurfaceView surfaceView;
    private LinearLayout overlay;
    private TextView titleText;
    private TextView hintText;

    private LibVLC libVlc;
    private MediaPlayer mediaPlayer;
    private boolean surfaceReady;
    private boolean pendingPlay, releasing, destroyed;
    private String pendingUri;
    private boolean playing, wantPause, loaded;
    private long generation, pendingSeek = -1;
    private int volume = 100;
    private final DlnaController controller = DlnaController.get();
    private long durationMs;
    private long lastPositionMs;

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (mediaPlayer != null && playing) {
                long time = mediaPlayer.getTime();
                // Asked straight from the player: some demuxers report the length late, so
                // waiting for the LengthChanged event alone would leave the control point
                // showing 0:00:00 for the whole file
                long length = mediaPlayer.getLength();
                if (length > 0) {
                    durationMs = length;
                }
                lastPositionMs = time;
                controller.progress(DlnaPlayerActivity.this, generation, time, durationMs);
            }
            main.postDelayed(this, PROGRESS_PERIOD_MS);
        }
    };

    private final SurfaceHolder.Callback surfaceCallbacks = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            surfaceReady = true;
            attachSurface(holder.getSurface(), holder);
            startWhenReady();
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (mediaPlayer != null) {
                mediaPlayer.getVLCVout().setWindowSize(width, height);
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
            if (mediaPlayer != null) {
                mediaPlayer.getVLCVout().detachViews();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.airplay.android.TvWindow.apply(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(surfaceCallbacks);

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(24), dp(24), dp(24), dp(16));
        overlay.setBackgroundColor(0x88000000);

        titleText = new TextView(this);
        titleText.setTextColor(0xFFFFFFFF);
        titleText.setTextSize(18);
        hintText = new TextView(this);
        hintText.setTextColor(0xFFBBBBBB);
        hintText.setTextSize(13);
        hintText.setPadding(0, dp(6), 0, 0);
        hintText.setText(getString(R.string.dlna_controls_hint));
        overlay.addView(titleText);
        overlay.addView(hintText);
        overlay.setVisibility(View.GONE);
        root.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM));

        setContentView(root);
        overlay.requestFocus();

        ArrayList<String> args = new ArrayList<>(Arrays.asList(
                // Local network streams: a couple of seconds of buffer absorbs Wi-Fi jitter
                "--network-caching=2000",
                "--audio-time-stretch",
                "--no-metadata-network-access"));
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            args.add("--quiet");
        }
        libVlc = new LibVLC(getApplicationContext(), args);
        DlnaController.get().attachPlayer(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.removeCallbacks(progressTicker);
        main.postDelayed(progressTicker, PROGRESS_PERIOD_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(progressTicker);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(progressTicker);
        overlay.removeCallbacks(hideOverlay);
        destroyed = true;
        pendingPlay = false;
        releasePlayer();
    }

    @Override
    public void onPlay(String uri, String title, long version, boolean paused) {
        if (destroyed || isFinishing()) return;
        generation = version;
        pendingSeek = -1;
        lastPositionMs = durationMs = 0;
        wantPause = paused;
        titleText.setText(title.isEmpty() ? getString(R.string.dlna_playing) : title);
        revealOverlay();
        pendingUri = uri;
        pendingPlay = true;
        releasePlayer();
    }

    private void startWhenReady() {
        if (destroyed || releasing || !pendingPlay || !surfaceReady) return;
        pendingPlay = false;
        startPlayback(pendingUri);
    }

    @Override public void onPauseRequested() {
        wantPause = true;
        applyPause();
    }

    @Override public void onResumeRequested() {
        boolean resume = wantPause;
        wantPause = false;
        if (loaded && resume && !playing) mediaPlayer.play();
    }

    @Override public void onStopRequested() { finishPlayback(); }

    @Override public void onSeek(long ms) {
        pendingSeek = ms;
        applySeek();
    }

    private void applySeek() {
        if (loaded && pendingSeek >= 0 && mediaPlayer.isSeekable()) {
            mediaPlayer.setTime(pendingSeek);
            lastPositionMs = pendingSeek;
            pendingSeek = -1;
        }
    }

    @Override public void onVolume(int percent) {
        volume = percent;
        if (loaded) mediaPlayer.setVolume(volume);
    }

    // ---- Remote keys --------------------------------------------------------------------

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return super.onKeyDown(keyCode, event);
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (wantPause) controller.onPlay(); else controller.onPause();
                revealOverlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                controller.onPlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                controller.onPause();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seekBy(-SEEK_STEP_MS);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seekBy(SEEK_STEP_MS);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                stepVolume(10);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                stepVolume(-10);
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    private void seekBy(long deltaMs) {
        if (!loaded) return;
        long target = lastPositionMs + deltaMs;
        long limit = durationMs > 0 ? durationMs - 500 : target;
        controller.onSeek(Math.max(0, Math.min(target, limit)));
        lastPositionMs = Math.max(0, Math.min(target, limit));
        revealOverlay();
    }

    private void stepVolume(int delta) {
        if (mediaPlayer == null) return;
        int volume = Math.max(0, Math.min(100, controller.volume() + delta));
        controller.onVolume(volume);
        titleText.setText(getString(R.string.dlna_volume, volume));
        revealOverlay();
    }

    private void applyPause() {
        if (loaded && playing) {
            playing = false;
            mediaPlayer.pause();
            revealOverlay();
        }
    }

    private void finishPlayback() {
        pendingPlay = false;
        releasePlayer();
        finish();
    }

    // Stop can wait on network I/O. Detach views on main, then serialize native
    // teardown ahead of any replacement player, including rapid URI changes.
    private void releasePlayer() {
        if (releasing) return;
        MediaPlayer old = mediaPlayer;
        mediaPlayer = null;
        loaded = playing = false;
        if (old == null) {
            released();
            return;
        }
        releasing = true;
        old.setEventListener(null);
        old.getVLCVout().detachViews();
        new Thread(() -> {
            try {
                try { old.stop(); }
                finally { old.release(); }
            } catch (RuntimeException failure) {
                android.util.Log.w(TAG, "VLC shutdown failed", failure);
            } finally { main.post(this::released); }
        }, "VlcStop").start();
    }

    private void released() {
        releasing = false;
        if (destroyed) {
            try {
                if (libVlc != null) libVlc.release();
            } finally {
                libVlc = null;
                controller.detachPlayer(this);
            }
        } else startWhenReady();
    }

    // ---- libVLC plumbing ----------------------------------------------------------------

    private void attachSurface(Surface surface, SurfaceHolder holder) {
        if (mediaPlayer == null) return;
        IVLCVout vout = mediaPlayer.getVLCVout();
        if (!vout.areViewsAttached()) {
            vout.setVideoSurface(surface, holder);
            vout.attachViews();
        }
    }

    private void startPlayback(String uri) {
        if (!controller.current(this, generation) || isFinishing()) return;
        MediaPlayer next = new MediaPlayer(libVlc);
        mediaPlayer = next;
        next.setVideoScale(MediaPlayer.ScaleType.SURFACE_BEST_FIT);
        long version = generation;
        next.setEventListener(event -> {
            if (mediaPlayer == next && controller.current(this, version)) onVlcEvent(event);
        });
        Media media = new Media(libVlc, android.net.Uri.parse(uri));
        try {
            media.addOption(":network-caching=" + MediaSource.cacheMs(uri));
            if (wantPause) media.addOption(":start-paused");
            next.setMedia(media);
        } finally { media.release(); }
        SurfaceHolder holder = surfaceView.getHolder();
        attachSurface(holder.getSurface(), holder);
        next.getVLCVout().setWindowSize(surfaceView.getWidth(), surfaceView.getHeight());
        loaded = true;
        next.setVolume(volume);
        next.play();
    }

    private void onVlcEvent(MediaPlayer.Event event) {
        switch (event.type) {
            case MediaPlayer.Event.Playing:
                playing = true;
                mediaPlayer.setVolume(volume);
                controller.started(this, generation, durationMs);
                applySeek();
                if (wantPause) applyPause();
                else overlay.setVisibility(View.GONE);
                break;
            case MediaPlayer.Event.SeekableChanged:
                applySeek();
                break;
            case MediaPlayer.Event.Paused:
                playing = false;
                if (!wantPause) mediaPlayer.play();
                break;
            case MediaPlayer.Event.EndReached:
            case MediaPlayer.Event.Stopped:
                controller.ended(this, generation, false);
                break;
            case MediaPlayer.Event.EncounteredError:
                android.widget.Toast.makeText(this, R.string.dlna_error, android.widget.Toast.LENGTH_LONG).show();
                controller.ended(this, generation, true);
                break;
            case MediaPlayer.Event.LengthChanged:
                durationMs = event.getLengthChanged();
                controller.progress(this, generation, lastPositionMs, durationMs);
                break;
            default:
                break;
        }
    }

    private void revealOverlay() {
        overlay.setVisibility(View.VISIBLE);
        overlay.removeCallbacks(hideOverlay);
        overlay.postDelayed(hideOverlay, 4000);
    }

    private final Runnable hideOverlay = () -> overlay.setVisibility(View.GONE);

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
