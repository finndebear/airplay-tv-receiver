package com.airplay.android.dlna;

import com.airplay.android.PlaybackSession;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class DlnaSessionTest {
    private static class Player implements DlnaController.Player {
        int plays;
        public void onPlay(String uri, String title, long generation, boolean paused) { plays++; }
        public void onPauseRequested() {}
        public void onResumeRequested() {}
        public void onStopRequested() {}
        public void onSeek(long ms) {}
        public void onVolume(int percent) {}
    }

    @Test public void dlnaReturnsAnUpnpBusyFaultWhileAirPlayOwnsTheScreen() {
        Object airPlay = new Object();
        assertTrue(PlaybackSession.get().acquire(airPlay));
        EmbeddedChannel channel = new EmbeddedChannel(new DlnaHttpHandler("TV", "id", "http://tv/", new DlnaController()));
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST,
                "/control/AVTransport", Unpooled.copiedBuffer(
                        "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                        + "<InstanceID>0</InstanceID><CurrentURI>http://192.168.1.1/video.mp4</CurrentURI></u:SetAVTransportURI>", StandardCharsets.UTF_8));
        request.headers().set("SOAPACTION", "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI");
        try {
            channel.writeInbound(request);
            FullHttpResponse response = channel.readOutbound();
            try {
                assertEquals(500, response.status().code());
                assertTrue(response.content().toString(StandardCharsets.UTF_8).contains("701"));
            } finally { response.release(); }
        } finally {
            channel.finishAndReleaseAll();
            PlaybackSession.get().release(airPlay);
        }
    }

    @Test public void pausedDlnaHoldsTheScreenUntilItsPlayerHasBeenReleased() {
        DlnaController controller = new DlnaController();
        Player player = new Player();
        Object airPlay = new Object();
        try {
            assertTrue(controller.onSetUri("http://sender/movie", null));
            assertTrue(controller.onPlay());
            controller.attachPlayer(player);
            controller.onPause();
            assertEquals(1, player.plays);
            assertFalse(PlaybackSession.get().acquire(airPlay));
            controller.detachPlayer(player);
            assertTrue(PlaybackSession.get().acquire(airPlay));
        } finally {
            controller.detachPlayer(player);
            controller.onStopPlayback();
            PlaybackSession.get().release(airPlay);
        }
    }

    @Test public void oldActivityCannotUnlockAnAttachedReplacement() {
        DlnaController controller = new DlnaController();
        Player old = new Player(), replacement = new Player();
        Object airPlay = new Object();
        try {
            assertTrue(controller.onSetUri("http://sender/movie", null));
            assertTrue(controller.onPlay());
            controller.attachPlayer(old);
            controller.attachPlayer(replacement);
            controller.detachPlayer(old);
            assertFalse(PlaybackSession.get().acquire(airPlay));
            controller.detachPlayer(replacement);
            assertTrue(PlaybackSession.get().acquire(airPlay));
        } finally {
            controller.detachPlayer(replacement);
            controller.onStopPlayback();
            PlaybackSession.get().release(airPlay);
        }
    }
}
