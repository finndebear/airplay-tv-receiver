package com.airplay.android.server;

import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import android.util.Log;

import com.airplay.android.VideoCallbackInterface;
import com.airplay.android.VideoHolder;
import com.github.serezhka.jap2lib.AirPlay;
import com.github.serezhka.jap2lib.rtsp.AudioStreamInfo;
import com.github.serezhka.jap2lib.rtsp.MediaStreamInfo;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.rtsp.RtspDecoder;
import io.netty.handler.codec.rtsp.RtspEncoder;
import io.netty.handler.codec.rtsp.RtspResponseStatuses;
import io.netty.handler.codec.rtsp.RtspVersions;

public class RtspControlServer {
    private static final String TAG = "RtspControlServer";
    /** Volume the sender sends for the mute at the very bottom of its slider. */
    private static final float MUTE_DB = -144f;
    /** Quietest step the slider reaches before it mutes. */
    private static final float MIN_DB = -30f;

    private final int airPlayPort;
    private final int airTunesPort;
    private final VideoCallbackInterface callback;
    private io.netty.channel.Channel listener;
    private volatile RtspHandler owner;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private DefaultEventExecutorGroup sessions;

    /**
     * Audio and video belong to the same control connection. PlaybackSession arbitrates
     * ownership of the one TV screen across AirPlay and DLNA.
     *
     * <p>They have to be held onto rather than left to their threads, because each one owns a
     * socket and the audio one an AAC decoder as well. MediaCodec instances are a device wide
     * resource, and a session that walks off with one leaves fewer for the next.
     */
    private final Object sessionLock = new Object();
    private MirroringReceiver mirroringReceiver;
    private AudioReceiver audioReceiver;
    private AudioControlServer audioControlServer;
    /**
     * Where the sender's volume slider stands, in the decibels of attenuation AirPlay states it
     * in: 0 is the samples untouched, {@link #MIN_DB} the quietest step and {@link #MUTE_DB} mute.
     * Held so GET_PARAMETER can answer with the value actually in force.
     */
    private volatile float volumeDb;

    public RtspControlServer(int airPlayPort, int airTunesPort, VideoCallbackInterface callback) {
        this.airPlayPort = airPlayPort;
        this.airTunesPort = airTunesPort;
        this.callback = callback;
    }

    public void start(InetAddress address) throws Exception {
        io.netty.util.internal.logging.InternalLoggerFactory.setDefaultFactory(
                io.netty.util.internal.logging.JdkLoggerFactory.INSTANCE);
        java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING);
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(1);
        sessions = new DefaultEventExecutorGroup(1);
        ConnectionLimit connections = new ConnectionLimit(16);

        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .localAddress(new InetSocketAddress(address, airTunesPort))
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (!connections.admit(ch)) return;
                        ch.pipeline().addLast(new RtspDecoder(), new RtspEncoder(),
                                new HttpObjectAggregator(64 * 1024));
                        ch.pipeline().addLast(sessions, new RtspHandler(new AirPlay()));
                    }
                })
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true);

        listener = bootstrap.bind().sync().channel();
        Log.i(TAG, "Netty RTSP control server listening on port " + airTunesPort);
    }

    public void stop() {
        if (listener != null) listener.close().syncUninterruptibly();
        if (workerGroup != null) workerGroup.shutdownGracefully(0, 5, java.util.concurrent.TimeUnit.SECONDS).syncUninterruptibly();
        if (sessions != null) sessions.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        if (bossGroup != null) bossGroup.shutdownGracefully(0, 5, java.util.concurrent.TimeUnit.SECONDS).syncUninterruptibly();
        synchronized (sessionLock) {
            com.airplay.android.PlaybackSession.get().release(owner);
            owner = null;
        }
        endVideo();
        endAudio();
    }

    /** Stops the mirroring receiver and lets go of the video decoder and the surface. */
    private void endVideo() {
        MirroringReceiver mirroring;
        synchronized (sessionLock) {
            mirroring = mirroringReceiver;
            mirroringReceiver = null;
        }
        if (mirroring != null) {
            Log.i(TAG, "Ending the video session");
            mirroring.stop();
        }
        VideoHolder.notifySessionEnded();
        callback.onVideoStopped();
    }

    /**
     * Stops the audio receiver and its control channel, and lets go of the AAC decoder and the
     * AudioTrack with them. The receiver goes first, so that nothing is still being written by the
     * time the track is handed back.
     */
    private void endAudio() {
        AudioReceiver audio;
        AudioControlServer control;
        synchronized (sessionLock) {
            audio = audioReceiver;
            audioReceiver = null;
            control = audioControlServer;
            audioControlServer = null;
        }
        if (audio == null && control == null) {
            if (owner == null) { volumeDb = 0f; com.airplay.android.AudioOutput.end(); }
            return;
        }
        Log.i(TAG, "Ending the audio session");
        if (audio != null) audio.stop();
        if (control != null) control.stop();
        // In step with the gain the holder drops, so a fresh session starts at full scale
        volumeDb = 0f;
        com.airplay.android.AudioOutput.end();
        callback.onAudioStopped();
    }

    /**
     * Turns AirPlay's attenuation in decibels into the linear gain an AudioTrack takes. Anything
     * below the step the slider bottoms out at, short of the mute itself, is pulled back up to
     * that step, so a stray reading cannot silence the stream outright.
     */
    static float gainForDb(float db) {
        if (db <= MUTE_DB) return 0f;
        if (db >= 0f) return 1f;
        return (float) Math.pow(10.0, Math.max(db, MIN_DB) / 20.0);
    }

    private class RtspHandler extends io.netty.channel.SimpleChannelInboundHandler<FullHttpRequest> {

        private final AirPlay airPlay;
        private long activityNs;

        RtspHandler(AirPlay airPlay) {
            this.airPlay = airPlay;
        }

        @Override public void channelActive(ChannelHandlerContext ctx) throws Exception {
            activityNs = System.nanoTime();
            ctx.executor().schedule(() -> checkIdle(ctx), 15, TimeUnit.SECONDS);
            super.channelActive(ctx);
        }

        private void checkIdle(ChannelHandlerContext ctx) {
            if (!ctx.channel().isActive()) return;
            long active = activityNs;
            int timeout = 20;
            if (owner == this && (audioReceiver != null || mirroringReceiver != null)) {
                if (audioReceiver != null) active = Math.max(active, audioReceiver.lastActivityNs());
                if (mirroringReceiver != null) active = Math.max(active, mirroringReceiver.lastActivityNs());
                timeout = 300;
            }
            if (System.nanoTime() - active >= TimeUnit.SECONDS.toNanos(timeout)) ctx.close();
            else ctx.executor().schedule(() -> checkIdle(ctx), 10, TimeUnit.SECONDS);
        }

        /** Scheduled on the same executor as SETUP and TEARDOWN. Old readers cannot end replacements. */
        private void mediaEnded(ChannelHandlerContext ctx, Object source) {
            if (ctx.executor().isShuttingDown()) return;
            ctx.executor().execute(() -> {
                if (owner != this) return;
                if (source == mirroringReceiver) endVideo();
                else if (source == audioReceiver) endAudio();
                else return;
                releaseIfIdle();
            });
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            Log.i(TAG, "Control connection closed");
            synchronized (sessionLock) {
                if (owner == this) {
                    owner = null;
                    endVideo();
                    endAudio();
                    com.airplay.android.PlaybackSession.get().release(this);
                }
            }
            super.channelInactive(ctx);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
            String method = request.method().toString();
            activityNs = System.nanoTime();
            DefaultFullHttpResponse response = createResponse(request);
            try {
                handleRequest(ctx, request, response);
            } catch (Exception e) {
                Log.e(TAG, "Error handling RTSP request", e);
                response.content().clear();
                response.setStatus(RtspResponseStatuses.INTERNAL_SERVER_ERROR);
            }
            // A malformed/unsupported SETUP must not reserve the single receiver forever.
            if ("SETUP".equals(method) && response.status().code() != 200) {
                releaseIfIdle();
            }
            HttpUtil.setContentLength(response, response.content().readableBytes());
            ctx.writeAndFlush(response);
        }

        private FullHttpResponse handleRequest(ChannelHandlerContext ctx, FullHttpRequest request, DefaultFullHttpResponse response) throws Exception {
            String method = request.method().toString();
            String uri = request.uri();

            switch (uri) {
                case "/info": {

                    airPlay.info(new ByteBufOutputStream(response.content()));
                    return response;
                }
                case "/pair-setup": {

                    airPlay.pairSetup(new ByteBufOutputStream(response.content()));
                    return response;
                }
                case "/pair-verify": {

                    airPlay.pairVerify(new ByteBufInputStream(request.content()),
                            new ByteBufOutputStream(response.content()));
                    return response;
                }
                case "/fp-setup": {

                    airPlay.fairPlaySetup(new ByteBufInputStream(request.content()),
                            new ByteBufOutputStream(response.content()));
                    return response;
                }
                case "/feedback":
                case "/audioMode": {

                    return response;
                }
            }

            if (("FLUSH".equals(method) || "TEARDOWN".equals(method)
                    || "SET_PARAMETER".equals(method)) && owner != this) {
                return response.setStatus(RtspResponseStatuses.SESSION_NOT_FOUND);
            }
            if ("SETUP".equals(method)) {
                return handleSetup(ctx, request, response);
            } else if ("RECORD".equals(method)) {

                response.headers().add("Audio-Latency", "11025");
                response.headers().add("Audio-Jack-Status", "connected; type=analog");
                return response;
            } else if ("GET_PARAMETER".equals(method)) {

                response.headers().add("Content-Type", "text/parameters");
                String body = String.format(Locale.US, "volume: %f\r\n", volumeDb);
                response.content().writeBytes(body.getBytes(StandardCharsets.US_ASCII));
                return response;
            } else if ("SET_PARAMETER".equals(method)) {
                handleSetParameter(request);

                return response;
            } else if ("FLUSH".equals(method)) {
                AudioReceiver receiver;
                synchronized (sessionLock) { receiver = audioReceiver; }
                if (receiver != null) receiver.flush();

                return response;
            } else if ("TEARDOWN".equals(method)) {
                handleTeardown(request);

                return response;
            }

            return response.setStatus(RtspResponseStatuses.NOT_IMPLEMENTED);
        }

        private InetAddress address(java.net.SocketAddress address) {
            return address instanceof InetSocketAddress ? ((InetSocketAddress) address).getAddress() : null;
        }

        private FullHttpResponse handleSetup(ChannelHandlerContext ctx, FullHttpRequest request, DefaultFullHttpResponse response) throws Exception {
            if (!callback.approveSender(airPlay.senderIdentity(), String.valueOf(ctx.channel().remoteAddress()))) {
                return response.setStatus(RtspResponseStatuses.FORBIDDEN);
            }
            synchronized (sessionLock) {
                if (owner != null && owner != this) {
                    return response.setStatus(RtspResponseStatuses.NOT_ENOUGH_BANDWIDTH);
                }
                if (!com.airplay.android.PlaybackSession.get().acquire(this)) {
                    return response.setStatus(RtspResponseStatuses.NOT_ENOUGH_BANDWIDTH);
                }
                owner = this;
            }


            InetAddress local = address(ctx.channel().localAddress());
            InetAddress peer = address(ctx.channel().remoteAddress());
            request.content().markReaderIndex();
            MediaStreamInfo mediaStreamInfo = null;
            try {
                mediaStreamInfo = airPlay.rtspGetMediaStreamInfo(
                        new ByteBufInputStream(request.content()));
            } catch (Exception e) {
                return response.setStatus(RtspResponseStatuses.BAD_REQUEST);
            }

            if (mediaStreamInfo == null) {
                // Encryption setup - reset reader index and parse ekey/eiv
                request.content().resetReaderIndex();
                airPlay.rtspSetupEncryption(new ByteBufInputStream(request.content()));
                Log.i(TAG, "Encryption setup done");
                return response;
            }

            switch (mediaStreamInfo.getStreamType()) {
                case VIDEO: {
                    endVideo();

                    MirroringReceiver receiver = new MirroringReceiver(airPlayPort, airPlay, callback, local, peer);
                    receiver.onEnded(() -> mediaEnded(ctx, receiver));
                    try {
                        receiver.open();
                        airPlay.rtspSetupVideo(new ByteBufOutputStream(response.content()),
                                receiver.dataPort(), airTunesPort, 7011);
                        mirroringReceiver = receiver;
                        new Thread(receiver, "AirPlayVideo").start();
                        return response;
                    } catch (Exception | Error failure) {
                        mirroringReceiver = null;
                        receiver.stop();
                        throw failure;
                    }
                }
                case AUDIO: {
                    AudioStreamInfo audioInfo = (AudioStreamInfo) mediaStreamInfo;
                    Log.i(TAG, "Setting up AUDIO stream, format: " + audioInfo.getAudioFormat() +
                            ", compression: " + audioInfo.getCompressionType());

                    if (audioInfo.getAudioFormat() == null
                            || !audioInfo.getAudioFormat().isAacEld()
                            || audioInfo.getCompressionType() != AudioStreamInfo.CompressionType.AAC_ELD
                            || (audioInfo.getSamplesPerFrame() != 0 && audioInfo.getSamplesPerFrame() != 480)) {

                        return response.setStatus(RtspResponseStatuses.UNSUPPORTED_TRANSPORT);
                    }
                    float previousDb = volumeDb;
                    endAudio();
                    volumeDb = previousDb;
                    int sampleRate = audioInfo.getAudioFormat().sampleRate;
                    int channels = audioInfo.getAudioFormat().channels;

                    AudioReceiver receiver = new AudioReceiver(airPlay, callback, sampleRate, channels, local, peer);
                    AudioControlServer control = new AudioControlServer(local, peer);
                    receiver.onEnded(() -> mediaEnded(ctx, receiver));
                    try {
                        receiver.open();
                        control.open();
                        airPlay.rtspSetupAudio(new ByteBufOutputStream(response.content()),
                                receiver.getPort(), control.getPort());
                        callback.onAudioFormat(sampleRate, channels);
                        com.airplay.android.AudioOutput.volume(gainForDb(volumeDb));
                        audioReceiver = receiver;
                        audioControlServer = control;
                        new Thread(receiver, "AirPlayAudio").start();
                        new Thread(control, "AirPlaySync").start();
                        return response;
                    } catch (Exception | Error failure) {
                        audioReceiver = null;
                        audioControlServer = null;
                        receiver.stop();
                        control.stop();
                        com.airplay.android.AudioOutput.flush();
                        callback.onAudioStopped();
                        throw failure;
                    }
                }
            }
            return response.setStatus(RtspResponseStatuses.NOT_IMPLEMENTED);
        }

        /**
         * Reads the parameters the sender pushes mid-session. Only the volume is acted on: the
         * rest (artwork, track names, playback progress) belong to audio-only streaming and have
         * nowhere to go here.
         *
         * <p>The body is the plain RTSP form, one {@code name: value} to a line, and is only read
         * when the sender says that is what it sent; artwork arrives on the same method as a JPEG.
         */
        private void handleSetParameter(FullHttpRequest request) {
            String contentType = request.headers().get("Content-Type");
            if (contentType != null
                    && !contentType.toLowerCase(Locale.US).startsWith("text/parameters")) {
                Log.d(TAG, "Ignoring SET_PARAMETER of type " + contentType);
                return;
            }
            String body = request.content().toString(StandardCharsets.US_ASCII);
            for (String line : body.split("\r\n|\n")) {
                int colon = line.indexOf(':');
                if (colon < 0 || !"volume".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    continue;
                }
                try {
                    float db = Float.parseFloat(line.substring(colon + 1).trim());
                    if (!Float.isFinite(db)) continue;
                    volumeDb = db;
                    float gain = gainForDb(db);
                    Log.i(TAG, "Sender set the volume to " + db + "dB, gain " + gain);
                    com.airplay.android.AudioOutput.volume(gain);
                } catch (NumberFormatException e) {
                    Log.w(TAG, "Invalid sender volume");
                }
            }
        }

        private void handleTeardown(FullHttpRequest request) {
            MediaStreamInfo info = null;
            try {
                if (request.content().isReadable()) info = airPlay.rtspGetMediaStreamInfo(new ByteBufInputStream(request.content()));
            } catch (Exception e) {
                Log.w(TAG, "Could not read the teardown body, treating it as a full teardown", e);
            }
            Log.i(TAG, "TEARDOWN: " + (info != null ? info.getStreamType() : "all"));
            // A body naming one stream tears down only that one; an empty one ends the session
            if (info == null || info.getStreamType() == MediaStreamInfo.StreamType.VIDEO) {
                endVideo();
            }
            if (info == null || info.getStreamType() == MediaStreamInfo.StreamType.AUDIO) {
                endAudio();
            }
            releaseIfIdle();
        }

        private void releaseIfIdle() {
            synchronized (sessionLock) {
                if (owner == this && mirroringReceiver == null && audioReceiver == null) {
                    owner = null;
                    volumeDb = 0f;
                    com.airplay.android.AudioOutput.end();
                    com.airplay.android.PlaybackSession.get().release(this);
                }
            }
        }

        private DefaultFullHttpResponse createResponse(FullHttpRequest request) {
            return createResponse(request, RtspResponseStatuses.OK);
        }

        private DefaultFullHttpResponse createResponse(FullHttpRequest request,
                                                       HttpResponseStatus status) {
            DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                    RtspVersions.RTSP_1_0, status);
            response.headers().clear();
            String cSeq = request.headers().get("CSeq");
            if (cSeq != null) {
                response.headers().add("CSeq", cSeq);
            }
            return response;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Log.e(TAG, "Channel exception", cause);
            ctx.close();
        }
    }
}
