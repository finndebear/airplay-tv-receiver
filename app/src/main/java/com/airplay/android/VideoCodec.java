package com.airplay.android;

import android.view.Surface;
import java.nio.ByteBuffer;

/** A single asynchronous decoder. All callbacks carry the instance that produced them. */
interface VideoCodec extends AutoCloseable {
    interface Factory {
        VideoCodec create(VideoDecoderSession session, int width, int height, Surface surface) throws Exception;
    }

    void start();
    String getName();
    String tuning();
    void setOutputSurface(Surface surface);
    ByteBuffer getInputBuffer(int index);
    void submit(int index, int bytes, long ptsUs);
    void releaseOutput(int index, boolean render, long nowNs);
    void schedule(Runnable work, long delayMs);
    void cancel(Runnable work);
    @Override void close();
}
