package com.github.serezhka.jap2lib;

import com.dd.plist.BinaryPropertyListParser;
import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.github.serezhka.jap2lib.rtsp.AudioStreamInfo;
import com.github.serezhka.jap2lib.rtsp.MediaStreamInfo;
import com.github.serezhka.jap2lib.rtsp.VideoStreamInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.EnumSet;
import java.util.Map;

class RTSP {

    private static final Logger log = LoggerFactory.getLogger(RTSP.class);

    private String streamConnectionID;
    private byte[] encryptedAESKey;
    private byte[] eiv;
    private byte[] shk; // Session key for ChaCha20-Poly1305 (AP2 mode)

    static NSDictionary readRequest(InputStream in) throws Exception {
        return (NSDictionary) BinaryPropertyListParser.parse(in);
    }

    private static MediaStreamInfo.StreamType streamType(Map<?, ?> stream) {
        switch ((int) stream.get("type")) {
            case 110: return MediaStreamInfo.StreamType.VIDEO;
            case 96:
            case 103: return MediaStreamInfo.StreamType.AUDIO;
            default: throw new IllegalArgumentException("Unsupported stream type");
        }
    }

    // TEARDOWN can name both streams and must never mutate the current SETUP.
    static EnumSet<MediaStreamInfo.StreamType> teardownStreams(InputStream in) throws Exception {
        NSDictionary request = readRequest(in);
        EnumSet<MediaStreamInfo.StreamType> types = EnumSet.noneOf(MediaStreamInfo.StreamType.class);
        if (request.containsKey("streams")) {
            for (Object stream : (Object[]) request.get("streams").toJavaObject()) {
                types.add(streamType((Map<?, ?>) stream));
            }
        }
        return types.isEmpty() ? EnumSet.allOf(MediaStreamInfo.StreamType.class) : types;
    }

    MediaStreamInfo getMediaStreamInfo(NSDictionary request) {
        if (!request.containsKey("streams")) return null;
        // The sender negotiates one stream per SETUP.
        Map<?, ?> stream = (Map<?, ?>) ((Object[]) request.get("streams").toJavaObject())[0];
        if (streamType(stream) == MediaStreamInfo.StreamType.VIDEO) {
            if (stream.containsKey("streamConnectionID")) {
                // dd-plist selects Integer or Long according to the value.
                Number id = (Number) stream.get("streamConnectionID");
                streamConnectionID = Long.toUnsignedString(id.longValue());
            }
            return new VideoStreamInfo(streamConnectionID);
        }

        AudioStreamInfo.AudioStreamInfoBuilder builder = new AudioStreamInfo.AudioStreamInfoBuilder();
        if (stream.containsKey("ct")) {
            builder.compressionType(AudioStreamInfo.CompressionType.fromCode((int) stream.get("ct")));
        }
        if (stream.containsKey("audioFormat")) {
            long code = ((Number) stream.get("audioFormat")).longValue();
            builder.audioFormat(AudioStreamInfo.AudioFormat.fromCode(code));
        }
        if (stream.containsKey("spf")) builder.samplesPerFrame((int) stream.get("spf"));
        Object value = stream.get("shk");
        if (value instanceof byte[]) {
            shk = (byte[]) value;
        } else if (value instanceof com.dd.plist.NSObject) {
            shk = (byte[]) ((com.dd.plist.NSObject) value).toJavaObject();
        } else if (value == null) {
            log.warn("No shk in audio stream plist!");
        }
        return builder.build();
    }

    void setup(NSDictionary request) {
        if (!request.containsKey("ekey") && !request.containsKey("eiv")) {
            throw new IllegalArgumentException("Missing setup parameters");
        }
        byte[] key = request.containsKey("ekey") ? (byte[]) request.get("ekey").toJavaObject() : encryptedAESKey;
        byte[] iv = request.containsKey("eiv") ? (byte[]) request.get("eiv").toJavaObject() : eiv;
        encryptedAESKey = key;
        eiv = iv;
    }

    void setupVideo(OutputStream out, int videoDataPort, int videoEventPort, int videoTimingPort) throws IOException {
        NSArray streams = new NSArray(1);
        NSDictionary dataStream = new NSDictionary();
        dataStream.put("dataPort", videoDataPort);
        dataStream.put("type", 110);
        streams.setValue(0, dataStream);

        NSDictionary response = new NSDictionary();
        response.put("streams", streams);
        response.put("eventPort", videoEventPort);
        response.put("timingPort", videoTimingPort);
        BinaryPropertyListWriter.write(out, response);
    }

    void setupAudio(OutputStream out, int audioDataPort, int audioControlPort) throws IOException {
        NSArray streams = new NSArray(1);
        NSDictionary dataStream = new NSDictionary();
        dataStream.put("dataPort", audioDataPort);
        dataStream.put("type", 96);
        dataStream.put("controlPort", audioControlPort);
        streams.setValue(0, dataStream);

        NSDictionary response = new NSDictionary();
        response.put("streams", streams);
        BinaryPropertyListWriter.write(out, response);
    }

    String getStreamConnectionID() {
        return streamConnectionID;
    }

    byte[] getEncryptedAESKey() {
        return encryptedAESKey;
    }

    byte[] getEiv() {
        return eiv;
    }

    byte[] getShk() {
        return shk;
    }
}
