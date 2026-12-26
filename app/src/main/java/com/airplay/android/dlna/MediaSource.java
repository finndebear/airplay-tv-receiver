package com.airplay.android.dlna;

import java.net.URI;
import java.net.InetAddress;

/** Direct LAN HTTP(S) sources only. Never resolve hostnames on the Netty loop. */
final class MediaSource {
    static boolean allowed(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getRawUserInfo() != null || uri.getPort() > 65535 || uri.getPort() == 0
                    || host == null || !host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
            InetAddress ip = InetAddress.getByName(host);
            return ip.isSiteLocalAddress() && host.equals(ip.getHostAddress());
        } catch (Exception invalid) { return false; }
    }

    static int cacheMs(String uri) {
        String path = URI.create(uri).getPath().toLowerCase(java.util.Locale.ROOT);
        return path.endsWith(".m3u8") || path.endsWith(".mpd") ? 800 : 2000;
    }
}
