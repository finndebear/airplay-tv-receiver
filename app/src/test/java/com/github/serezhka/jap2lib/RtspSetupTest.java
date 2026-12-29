package com.github.serezhka.jap2lib;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.github.serezhka.jap2lib.rtsp.VideoStreamInfo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import org.junit.Test;
import static org.junit.Assert.*;

public class RtspSetupTest {
    private static VideoStreamInfo video(AirPlay connection, long id) throws Exception {
        NSDictionary video = new NSDictionary();
        video.put("type", 110);
        video.put("streamConnectionID", id);
        NSArray streams = new NSArray(1);
        streams.setValue(0, video);
        NSDictionary body = new NSDictionary();
        body.put("streams", streams);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        BinaryPropertyListWriter.write(bytes, body);
        return (VideoStreamInfo) connection.rtspGetMediaStreamInfo(new ByteArrayInputStream(bytes.toByteArray()));
    }

    @Test public void videoIdsPreserveUnsignedValuesRegardlessOfPlistIntegerWidth() throws Exception {
        AirPlay connection = new AirPlay();
        for (long id : new long[]{123, 1L << 31, Long.MIN_VALUE, -1}) {
            assertEquals(Long.toUnsignedString(id), video(connection, id).getStreamConnectionID());
        }
    }

    @Test public void replacementVideoDoesNotInheritThePreviousStreamContext() throws Exception {
        AirPlay connection = new AirPlay();
        video(connection, 1L << 32);
        Field state = AirPlay.class.getDeclaredField("fairPlayVideoDecryptor");
        state.setAccessible(true);
        state.set(connection, new FairPlayVideoDecryptor(new byte[16], new byte[32], "4294967296"));
        video(connection, 1L << 33);
        connection.rtspSetupVideo(new ByteArrayOutputStream(), 7000, 5000, 7011);
        assertNull(state.get(connection));
    }
}
