package com.airplay.android.dlna;

import com.airplay.android.PlaybackSession;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.junit.Test;
import static org.junit.Assert.*;

public class DlnaControlTest {
    private static final String MOVIE = "http://192.168.1.2/SetAVTransportURI.mp4";
    private final DlnaController control = new DlnaController();

    private static class Player implements DlnaController.Player {
        int plays, pauses, stops, volume;
        long seek = -1;
        public void onPlay(String uri, String title, long generation, boolean paused) { plays++; }
        public void onPauseRequested() { pauses++; }
        public void onResumeRequested() {}
        public void onStopRequested() { stops++; }
        public void onSeek(long ms) { seek = ms; }
        public void onVolume(int value) { volume = value; }
    }

    private String request(String service, String action, String args, int code) {
        String body = "<s:Envelope xmlns:s='http://schemas.xmlsoap.org/soap/envelope/'><s:Body>"
                + "<a:" + action + " xmlns:a='urn:schemas-upnp-org:service:" + service + ":1'>"
                + args + "</a:" + action + "></s:Body></s:Envelope>";
        EmbeddedChannel channel = new EmbeddedChannel(new DlnaHttpHandler("TV", "id", "http://tv/", control));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST,
                "/control/" + service, Unpooled.copiedBuffer(body, StandardCharsets.UTF_8)));
        FullHttpResponse response = channel.readOutbound();
        try {
            String result = response.content().toString(StandardCharsets.UTF_8);
            assertEquals(result, code, response.status().code());
            assertFalse(channel.isOpen());
            return result;
        } finally { response.release(); channel.finishAndReleaseAll(); }
    }

    @Test public void initialUriDoesNotPlayOrOccupyScreen() {
        Object other = new Object();
        assertTrue(control.onSetUri(MOVIE, null));
        assertEquals("STOPPED", control.snapshot().transport);
        try { assertTrue(PlaybackSession.get().acquire(other)); }
        finally { PlaybackSession.get().release(other); }
    }

    @Test public void queuedPauseSeekAndVolumeAreAppliedToFirstPlayer() {
        Player player = new Player();
        try {
            control.onSetUri(MOVIE, null);
            control.onVolume(17);
            assertTrue(control.onPlay());
            assertEquals("TRANSITIONING", control.snapshot().transport);
            control.onPause();
            control.onSeek(450);
            control.attachPlayer(player);
            assertEquals(1, player.plays);
            assertEquals(1, player.pauses);
            assertEquals(450, player.seek);
            assertEquals(17, player.volume);
            control.started(player, control.snapshot().generation, 6000);
            assertEquals("PAUSED_PLAYBACK", control.snapshot().transport);
        } finally { control.detachPlayer(player); control.onStopPlayback(); }
    }

    @Test public void loadingMediaDoesNotHoldTheControllerLock() {
        Player player = new Player() {
            @Override public void onPlay(String uri, String title, long generation, boolean paused) {
                assertFalse(Thread.holdsLock(control));
                assertEquals(control.snapshot().generation, generation);
                control.onStopPlayback();
            }
        };
        try {
            control.onSetUri(MOVIE, null);
            control.onPlay();
            control.onPause();
            control.onSeek(450);
            control.attachPlayer(player);
            assertEquals(0, player.pauses);
            assertEquals(-1, player.seek);
        } finally { control.detachPlayer(player); control.onStopPlayback(); }
    }

    @Test public void staleMediaCallbacksCannotChangeReplacement() {
        Player player = new Player();
        try {
            control.onSetUri(MOVIE, null);
            control.onPlay();
            control.attachPlayer(player);
            long old = control.snapshot().generation;
            control.started(player, old, 7000);
            control.onSetUri(MOVIE + "?2", null);
            control.progress(player, old, 500, 3000);
            control.ended(player, old, true);
            assertEquals(0, control.snapshot().duration);
            assertEquals(0, control.snapshot().position);
            assertFalse(control.snapshot().error);
            assertEquals("TRANSITIONING", control.snapshot().transport);
            control.ended(player, control.snapshot().generation, true);
            assertTrue(control.snapshot().error);
            assertEquals("STOPPED", control.snapshot().transport);
        } finally { control.detachPlayer(player); control.onStopPlayback(); }
    }

    @Test public void clockIsAsciiAndOverflowSafe() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            assertEquals("1:01:01", DlnaController.formatClock(3661000));
            assertEquals(3659456, DlnaController.parseClock("1:00:59.4569"));
            assertEquals(200, DlnaController.parseClock("0:00:00.2"));
            for (String invalid : new String[]{"0:61:01", "0:00:60", "999999999999999999999:00:00",
                    "99999999999999999:00:00", "-1:22:30"})
                assertEquals(-1, DlnaController.parseClock(invalid));
        } finally { Locale.setDefault(saved); }
    }

    @Test public void namespacesCdataAndActionTextInUriArePreserved() {
        request("AVTransport", "SetAVTransportURI", "<a:InstanceID>0</a:InstanceID>"
                + "<a:CurrentURI><![CDATA[" + MOVIE + "?a=1&b=2]]></a:CurrentURI>", 200);
        assertEquals(MOVIE + "?a=1&b=2", control.snapshot().uri);
        request("AVTransport", "SetAVTransportURI", "<InstanceID>0</InstanceID>"
                + "<CurrentURI>" + MOVIE + "?a=1&amp;amp;b=2</CurrentURI>", 200);
        assertEquals(MOVIE + "?a=1&amp;b=2", control.snapshot().uri);
    }

    @Test public void rejectDoctypeDuplicateArgumentsAndActionMismatch() {
        assertThrows(Exception.class, () -> SoapCall.parse("AVTransport", "<!DOCTYPE a><Play/>", ""));
        assertThrows(Exception.class, () -> SoapCall.parse("AVTransport", "<Play><a/><a/></Play>", ""));
        assertThrows(Exception.class, () -> SoapCall.parse("AVTransport", "<Play/>", "Stop"));
    }

    @Test public void unsupportedArgumentsReturnUpnpFaults() {
        assertTrue(request("AVTransport", "Play", "<InstanceID>1</InstanceID>", 500).contains("718"));
        assertTrue(request("AVTransport", "Play", "<InstanceID>0</InstanceID><Speed>2</Speed>", 500).contains("717"));
        assertTrue(request("RenderingControl", "GetVolume",
                "<InstanceID>0</InstanceID><Channel>Other</Channel>", 500).contains("402"));
        assertTrue(request("AVTransport", "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit>"
                + "<Target>1:99:00</Target>", 500).contains("402"));
    }

    @Test public void volumeAndMuteHaveOneSourceOfTruth() {
        String args = "<InstanceID>0</InstanceID><Channel>Master</Channel>";
        control.onVolume(42);
        assertTrue(request("RenderingControl", "GetVolume", args, 200).contains(">42<"));
        request("RenderingControl", "SetMute", args + "<DesiredMute>true</DesiredMute>", 200);
        assertTrue(request("RenderingControl", "GetMute", args, 200).contains(">1<"));
        assertEquals(42, control.volume());
    }

    @Test public void onlyLocalWebSourcesAllowed() {
        assertTrue(MediaSource.allowed(MOVIE));
        assertTrue(MediaSource.allowed("https://10.1.2.3/movie.mkv"));
        for (String bad : new String[]{"file:///a", "http://127.0.0.1/x", "http://sender/x",
                "http://user@192.168.1.4/x", "http://1.2.3.4/x", "http://10.1.2.3:70000/x"})
            assertFalse(MediaSource.allowed(bad));
        assertEquals(800, MediaSource.cacheMs(MOVIE + ".m3u8?q=4"));
        assertEquals(2000, MediaSource.cacheMs(MOVIE));
    }

    @Test public void deviceDescriptionPlacesDlnaExtensionAfterStandardFields() throws Exception {
        String xml = DlnaXmls.deviceDescription("TV & kitchen", "id", "http://192.168.1.2:49152/");
        assertTrue(xml.indexOf("</serviceList>") < xml.indexOf("<dlna:X_DLNADOC>"));
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        Element root = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(
                xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
        assertEquals("TV & kitchen", root.getElementsByTagName("friendlyName").item(0).getTextContent());
        assertEquals(3, root.getElementsByTagName("service").getLength());
        assertEquals(1, root.getElementsByTagNameNS("urn:schemas-dlna-org:device-1-0", "X_DLNADOC").getLength());
    }

    @Test public void allScpdArgumentsReferenceDeclaredStateVariables() throws Exception {
        for (String service : new String[]{"AVTransport", "RenderingControl", "ConnectionManager"}) {
            byte[] xml = DlnaXmls.document("/scpd/" + service + ".xml", null);
            Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new java.io.ByteArrayInputStream(xml)).getDocumentElement();
            Set<String> names = new HashSet<>();
            NodeList states = root.getElementsByTagName("stateVariable");
            for (int i = 0; i < states.getLength(); i++) {
                Element state = (Element) states.item(i);
                assertEquals("0", state.getAttribute("sendEvents"));
                assertTrue(names.add(state.getElementsByTagName("name").item(0).getTextContent()));
            }
            NodeList args = root.getElementsByTagName("argument");
            assertTrue(args.getLength() > 0);
            for (int i = 0; i < args.getLength(); i++) {
                Element arg = (Element) args.item(i);
                assertEquals(1, arg.getElementsByTagName("name").getLength());
                assertEquals(1, arg.getElementsByTagName("direction").getLength());
                assertTrue(names.contains(arg.getElementsByTagName("relatedStateVariable").item(0).getTextContent()));
            }
        }
        String sink = request("ConnectionManager", "GetProtocolInfo", "", 200).split("<Sink>")[1].split("</Sink>")[0];
        for (String value : sink.split(",")) assertEquals(4, value.split(":").length);
    }
}
