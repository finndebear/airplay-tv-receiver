package com.github.serezhka.jap2lib;

import com.dd.plist.NSDictionary;
import com.github.serezhka.jap2lib.rtsp.MediaStreamInfo;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Responds on pairing setup, fairplay setup requests, decrypts data
 */
public class AirPlay {

    private final Pairing pairing;
    private final FairPlay fairplay;
    private final RTSP rtsp;

    private byte[] cachedAesKey;

    private FairPlayVideoDecryptor fairPlayVideoDecryptor;
    private FairPlayAudioDecryptor fairPlayAudioDecryptor;

    public AirPlay() {
        pairing = new Pairing();
        fairplay = new FairPlay();
        rtsp = new RTSP();
    }

    /**
     * Builds the shared Ed25519 identity keypair up front. Call it once at startup, off the
     * connection path, so the first sender does not wait ~0.5s for it mid-handshake.
     */
    public static void initializeIdentity(java.io.File directory, String name) throws Exception {
        Pairing.initialize(directory, name);
        Pairing.serverInfo();
    }
    public static String publicKeyHex() { return Pairing.publicKeyHex(); }
    public static String identityId() { return Pairing.identityId(); }

    /**
     * {@code /info}
     * <p>
     * Writes server info to output stream
     */
    public void info(OutputStream out) throws Exception {
        pairing.info(out);
    }

    /**
     * {@code /pair-setup}
     * <p>
     * Writes EdDSA public key bytes to output stream
     */
    public void pairSetup(OutputStream out) throws Exception {
        pairing.pairSetup(out);
    }

    /**
     * {@code /pair-verify}
     * <p>
     * On first request writes curve25519 public key + encrypted signature bytes to output stream;
     * On second request verifies signature
     */
    public void pairVerify(InputStream in, OutputStream out) throws Exception {
        pairing.pairVerify(in, out);
    }

    /**
     * Pair was verified successfully
     */
    public String senderIdentity() { return pairing.senderIdentity(); }

    public boolean isPairVerified() {
        return pairing.isPairVerified();
    }

    /**
     * {@code /fp-setup}
     * <p>
     * Writes fp-setup response bytes to output stream
     */
    public void fairPlaySetup(InputStream in, OutputStream out) throws Exception {
        fairplay.fairPlaySetup(in, out);
    }

    /**
     * Retrieves information about media stream from RTSP SETUP request
     *
     * @return null if there's no stream info
     */
    public MediaStreamInfo rtspGetMediaStreamInfo(InputStream in) throws Exception {
        return rtsp.getMediaStreamInfo(RTSP.readRequest(in));
    }

    /** Parse once and apply the streamless setup only after validating its parameters. */
    public MediaStreamInfo rtspSetup(InputStream in) throws Exception {
        NSDictionary request = RTSP.readRequest(in);
        MediaStreamInfo stream = rtsp.getMediaStreamInfo(request);
        if (stream == null) setupEncryption(request);
        return stream;
    }

    public java.util.Set<MediaStreamInfo.StreamType> rtspTeardownStreams(InputStream in) throws Exception {
        return RTSP.teardownStreams(in);
    }

    /**
     * {@code RTSP SETUP ENCRYPTION}
     * <p>
     * Retrieves encrypted EAS key and IV
     */
    public void rtspSetupEncryption(InputStream in) throws Exception {
        setupEncryption(RTSP.readRequest(in));
    }

    private void setupEncryption(NSDictionary request) {
        rtsp.setup(request);
        cachedAesKey = null;
        fairPlayAudioDecryptor = null;
        fairPlayVideoDecryptor = null;
    }

    /**
     * {@code RTSP SETUP VIDEO}
     * <p>
     * Writes video event, data and timing ports info to output stream
     */
    public void rtspSetupVideo(OutputStream out, int videoDataPort, int videoEventPort, int videoTimingPort) throws Exception {
        rtsp.setupVideo(out, videoDataPort, videoEventPort, videoTimingPort);
        // The old reader has stopped. A replacement video stream has its own byte position.
        fairPlayVideoDecryptor = null;
    }

    /**
     * {@code RTSP SETUP AUDIO}
     * <p>
     * Writes audio control and data ports info to output stream
     */
    public void rtspSetupAudio(OutputStream out, int audioDataPort, int audioControlPort) throws Exception {
        rtsp.setupAudio(out, audioDataPort, audioControlPort);
    }

    public synchronized byte[] getFairPlayAesKey() {
        if (cachedAesKey == null) cachedAesKey = fairplay.decryptAesKey(rtsp.getEncryptedAESKey());
        return cachedAesKey;
    }

    public byte[] getShk() {
        return rtsp.getShk();
    }

    /**
     * @return {@code true} if we got shared secret during pairing, ekey & stream connection id during RTSP SETUP
     */
    public boolean isFairPlayVideoDecryptorReady() {
        return pairing.getSharedSecret() != null && rtsp.getEncryptedAESKey() != null && rtsp.getStreamConnectionID() != null;
    }

    /**
     * @return {@code true} if we got shared secret during pairing, ekey & eiv during RTSP SETUP
     */
    public boolean isFairPlayAudioDecryptorReady() {
        return pairing.getSharedSecret() != null && rtsp.getEncryptedAESKey() != null && rtsp.getEiv() != null;
    }

    public void decryptVideo(byte[] video) throws Exception {
        if (fairPlayVideoDecryptor == null) {
            if (!isFairPlayVideoDecryptorReady()) {
                throw new IllegalStateException("FairPlayVideoDecryptor not ready!");
            }
            fairPlayVideoDecryptor = new FairPlayVideoDecryptor(getFairPlayAesKey(), pairing.getSharedSecret(), rtsp.getStreamConnectionID());
        }
        fairPlayVideoDecryptor.decrypt(video);
    }

    public void decryptAudio(byte[] audio, int audioLength) throws Exception {
        if (fairPlayAudioDecryptor == null) {
            if (!isFairPlayAudioDecryptorReady()) {
                throw new IllegalStateException("FairPlayAudioDecryptor not ready!");
            }
            fairPlayAudioDecryptor = new FairPlayAudioDecryptor(getFairPlayAesKey(), rtsp.getEiv(), pairing.getSharedSecret());
        }
        fairPlayAudioDecryptor.decrypt(audio, audioLength);
    }
}
