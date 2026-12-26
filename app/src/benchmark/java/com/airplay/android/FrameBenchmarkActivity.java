package com.airplay.android;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.Trace;
import android.util.Base64;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/** Exercise the real session and surface without depending on sender or Wi-Fi scheduling. */
public final class FrameBenchmarkActivity extends MainActivity {
    // One green 1080p H.264 IDR produced with libx264, no SEI. Only in this benchmark target.
    private static final String PARAMS = "AAAAAWdNQCrcB4AiflwEQAAAAwBAAAAeI8YM4AAAAAFo7g8sgA==";
    private static final String PICTURE = "AAAAAWWIhAS//ujJ/MsrL+PUNjcGBDJ2nHMI9HTDq9Ryj5DaMReURDAAAAMAAAMAAAMAAAMAAAir/M684NX9B3CQAAADAAAD"
            + "AAfgAAADAZcAAAMAioAAAELAAAA1AAADADJAAAA4gAAAP4AAAEyAAACGgAABAQAAAwGKAAADA7AAAAMAAAMAAAMAAAMAAAMA"
            + "AAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMA"
            + "AAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMA"
            + "AAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMA"
            + "AAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAAAMAABAR";

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean started;
    private SurfaceView video;
    private Bitmap sample;

    @Override public void surfaceCreated(SurfaceHolder holder) {
        super.surfaceCreated(holder);
        if (started) return;
        started = true;
        video = findViewById(R.id.surface_view);
        sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        byte[] config = Base64.decode(PARAMS, Base64.DEFAULT);
        byte[] picture = Base64.decode(PICTURE, Base64.DEFAULT);
        new Thread(() -> {
            Trace.beginAsyncSection("receiverFirstFrame", 1);
            VideoHolder.onVideoFormat(1920, 1080);
            VideoHolder.onSpsPpsData(config);
            for (int i = 0; i < 4; i++) VideoHolder.onVideoData(picture, 1_000_000L + i * 16667L);
            main.post(this::checkSurface);
        }, "FrameSource").start();
    }

    private void checkSurface() {
        if (isDestroyed() || !video.getHolder().getSurface().isValid()) return;
        PixelCopy.request(video, sample, status -> {
            if (isDestroyed()) return;
            int pixel = sample.getPixel(0, 0);
            if (status == PixelCopy.SUCCESS && Color.green(pixel) > Color.red(pixel) + 60) {
                Trace.endAsyncSection("receiverFirstFrame", 1);
                // Complete a UI traversal before the harness stops the startup trace.
                video.postOnAnimation(() -> {
                    reportFullyDrawn();
                    video.getRootView().invalidate();
                    video.postOnAnimation(() -> video.setContentDescription("frame rendered"));
                });
            } else {
                video.postOnAnimation(this::checkSurface);
            }
        }, main);
    }
}
