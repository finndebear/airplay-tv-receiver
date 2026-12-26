package com.airplay.android.dlna;

import android.util.Log;

import java.util.concurrent.TimeUnit;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;

/**
 * Ties the SSDP announcer and the control HTTP server into one UPnP MediaRenderer.
 *
 * <p>The renderer lives exactly as long as the AirPlay receiver (both are owned by the
 * foreground service), so the device shows up in cast lists only while the app is on screen.
 */
public final class DlnaRenderer {

    private static final String TAG = "DlnaRenderer";
    /** UPnP dynamic port range starts here; a few slots are tried in case one is taken. */
    private static final int BASE_PORT = 49152;
    private static final int PORT_ATTEMPTS = 16;
    private final String friendlyName;
    private final String uuid;
    private final DlnaController controller = DlnaController.get();

    private NioEventLoopGroup eventLoop;
    private Channel httpChannel;
    private SsdpServer ssdp;
    private final com.airplay.android.server.ConnectionLimit connections = new com.airplay.android.server.ConnectionLimit(24);
    private int httpPort;

    public DlnaRenderer(String friendlyName, String uuid) {
        this.friendlyName = friendlyName;
        this.uuid = uuid;
    }

    public void start(java.net.InetAddress address) throws Exception {
        try {
            eventLoop = new NioEventLoopGroup(1);
            httpChannel = bindHttp(address);
            if (httpChannel == null) {
                throw new IllegalStateException("No free port in " + BASE_PORT + "+"
                        + PORT_ATTEMPTS + " for the DLNA HTTP server");
            }

            String ip = address.getHostAddress();
            String urlBase = "http://" + ip + ":" + httpPort + "/";
            ssdp = new SsdpServer(urlBase + "description.xml", uuid);
            ssdp.start(address);

            Log.i(TAG, "DLNA renderer '" + friendlyName + "' at " + urlBase);
        } catch (Exception | LinkageError failure) {
            stop();
            throw failure;
        }
    }

    public void reannounce() throws java.io.IOException {
        SsdpServer announcer = ssdp;
        if (announcer != null) announcer.announceAlive();
    }

    public void stop() {
        if (ssdp != null) {
            ssdp.stop();
            ssdp = null;
        }
        if (httpChannel != null) {
            httpChannel.close().syncUninterruptibly();
            httpChannel = null;
        }
        if (eventLoop != null) {
            eventLoop.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS);
            eventLoop = null;
        }
        Log.i(TAG, "DLNA renderer stopped");
    }

    private Channel bindHttp(java.net.InetAddress address) throws InterruptedException {
        for (int attempt = 0; attempt < PORT_ATTEMPTS; attempt++) {
            final int port = BASE_PORT + attempt;
            byte[] description = DlnaXmls.deviceDescription(friendlyName, uuid,
                    "http://" + address.getHostAddress() + ":" + port + "/")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(eventLoop)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            if (!connections.admit(ch)) return;
                            ch.pipeline().addLast(
                                    new io.netty.handler.timeout.ReadTimeoutHandler(15),
                                    new HttpRequestDecoder(),
                                    new HttpResponseEncoder(),
                                    new HttpObjectAggregator(256 * 1024),
                                    new DlnaHttpHandler(description, controller));
                        }
                    })
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.TCP_NODELAY, true);
            try {
                Channel bound = bootstrap.bind(address, port).sync().channel();
                httpPort = port;
                return bound;
            } catch (Exception e) {
                Log.w(TAG, "Port " + port + " busy, trying next");
            }
        }
        return null;
    }
}
