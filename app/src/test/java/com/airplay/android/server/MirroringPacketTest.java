package com.airplay.android.server;
import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import static org.junit.Assert.*;
public class MirroringPacketTest {
 @Test public void multipleNalsConvertWithoutAllocatingAnotherPayload() {
  byte[] bytes={0,0,0,2,0x65,7,0,0,0,1,0x41};
  assertTrue(MirroringReceiver.convertToAnnexB(bytes));
  assertArrayEquals(new byte[]{0,0,0,1,0x65,7,0,0,0,1,0x41},bytes);
 }
 @Test public void corruptLengthsNeverReachTheDecoder() {
  for(byte[] bytes:new byte[][]{ {},{0,0,0},{0,0,0,0},{0,0,0,4,0x65},{0x7f,-1,-1,-1,0x65},{-1,-1,-1,-1,0x65} })
   assertFalse(MirroringReceiver.convertToAnnexB(bytes));
 }

 private static final byte[] CONFIG = {1, 66, 0, 30, -1, -31, 0, 1, 0x67, 1, 0, 1, 0x68};

 private static class Sink implements VideoCallbackInterface {
  MirroringReceiver receiver;
  final StringBuilder events = new StringBuilder();
  public void onVideo(byte[] bytes, long pts) {}
  public void onVideoFormat(int width, int height) { events.append(width).append('x').append(height); }
  public void onSpsPps(byte[] bytes) { events.append(" config"); }
  public void onAudio(byte[] bytes, long pts) {}
  public void onAudioFormat(int rate, int channels) {}
 }

 private String receiveConfig(byte[] payload, Sink sink) throws Exception {
  InetAddress local = InetAddress.getLoopbackAddress();
  MirroringReceiver receiver = new MirroringReceiver(0, new AirPlay(), sink, local, local);
  sink.receiver = receiver;
  receiver.open();
  try (Socket client = new Socket(local, receiver.dataPort())) {
   ByteBuffer header = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
   header.putInt(0, payload.length).putShort(4, (short) 1).putFloat(40, 1280).putFloat(44, 720);
   client.getOutputStream().write(header.array());
   client.getOutputStream().write(payload);
   client.shutdownOutput();
   receiver.run();
   return sink.events.toString();
  } finally { receiver.stop(); }
 }

 @Test public void onlyCompleteParameterSetsMayAnnounceAConnection() throws Exception {
  assertEquals("1280x720 config", receiveConfig(CONFIG, new Sink()));
  assertEquals("", receiveConfig(new byte[9], new Sink()));
  byte[] truncated = CONFIG.clone();
  truncated[11] = 2;
  assertEquals("", receiveConfig(truncated, new Sink()));
 }

 @Test public void stoppedReaderCannotPassParametersToTheNextSession() throws Exception {
  assertEquals("1280x720", receiveConfig(CONFIG, new Sink() {
   @Override public void onVideoFormat(int width, int height) {
    super.onVideoFormat(width, height);
    receiver.stop();
   }
  }));
 }
}
