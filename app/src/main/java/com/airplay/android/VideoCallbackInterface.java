package com.airplay.android;

public interface VideoCallbackInterface {
    default void onVideoStopped() {}
    default void onAudioStopped() {}
    default boolean approveSender(String identity, String address) { return true; }
    void onVideo(byte[] video, long ptsUs);
    void onVideoFormat(int width, int height);
    /** @param rtpTime sender timestamp at the negotiated sample rate, used to line them up with video */
    void onAudio(byte[] audio, long rtpTime);
    void onAudioFormat(int sampleRate, int channels);
    void onSpsPps(byte[] spsPps);
}
