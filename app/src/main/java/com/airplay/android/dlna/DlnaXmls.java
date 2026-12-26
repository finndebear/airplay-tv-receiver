package com.airplay.android.dlna;

/**
 * Builds the device description for this address and caches the three service documents.
 */
final class DlnaXmls {

    private DlnaXmls() {
    }

    /** SERVER header value, product token per the UPnP spec's shape. */
    static final String SERVER = "Android UPnP/1.0 AirPlayReceiver/1.6";

    static String deviceDescription(String friendlyName, String uuid, String urlBase) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\""
                + " xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\n"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>\n"
                + "<URLBase>" + urlBase + "</URLBase>\n"
                + "<device>\n"
                + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\n"
                + "<friendlyName>" + xmlEscape(friendlyName) + "</friendlyName>\n"
                + "<manufacturer>alexqem</manufacturer>\n"
                + "<manufacturerURL>https://github.com/alexqem/airplay-tv-receiver</manufacturerURL>\n"
                + "<modelDescription>AirPlay &amp; DLNA receiver for Android TV</modelDescription>\n"
                + "<modelName>AirPlay Receiver</modelName>\n"
                + "<modelNumber>1.6</modelNumber>\n"
                + "<UDN>uuid:" + uuid + "</UDN>\n"
                + "<dlna:X_DLNADOC>MR-1.0</dlna:X_DLNADOC>\n"
                + "<serviceList>\n"
                + service("AVTransport", "AVTransport")
                + service("RenderingControl", "RenderingControl")
                + service("ConnectionManager", "ConnectionManager")
                + "</serviceList>\n"
                + "</device>\n"
                + "</root>\n";
    }

    private static String service(String name, String id) {
        return "<service>\n"
                + "<serviceType>urn:schemas-upnp-org:service:" + name + ":1</serviceType>\n"
                + "<serviceId>urn:upnp-org:serviceId:" + id + "</serviceId>\n"
                + "<SCPDURL>/scpd/" + name + ".xml</SCPDURL>\n"
                + "<controlURL>/control/" + name + "</controlURL>\n"
                + "<eventSubURL/>\n"
                + "</service>\n";
    }

    private static byte[] read(String service) {
        try (java.io.InputStream in = DlnaXmls.class.getResourceAsStream("/upnp/" + service + ".xml");
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("Missing service description");
            byte[] buf = new byte[4096];
            int len;
            while ((len = in.read(buf)) >= 0) out.write(buf, 0, len);
            return out.toByteArray();
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    private static final byte[] TRANSPORT = read("AVTransport");
    private static final byte[] RENDERING = read("RenderingControl");
    private static final byte[] CONNECTION = read("ConnectionManager");

    static byte[] document(String path, byte[] description) {
        switch (path) {
            case "/description.xml": return description;
            case "/scpd/AVTransport.xml": return TRANSPORT;
            case "/scpd/RenderingControl.xml": return RENDERING;
            case "/scpd/ConnectionManager.xml": return CONNECTION;
            default: return null;
        }
    }

    static String xmlEscape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
