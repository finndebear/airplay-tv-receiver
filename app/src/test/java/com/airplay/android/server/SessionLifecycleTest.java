package com.airplay.android.server;
import com.airplay.android.*;
import com.github.serezhka.jap2lib.AirPlay;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class SessionLifecycleTest {
 private final VideoCallbackInterface sink=new VideoCallbackInterface(){public void onVideo(byte[] b,long p){} public void onVideoFormat(int w,int h){} public void onAudio(byte[] b,long p){} public void onAudioFormat(int s,int c){} public void onSpsPps(byte[] b){}};
 private Field field(Class<?> c,String name)throws Exception{Field f=c.getDeclaredField(name);f.setAccessible(true);return f;}
 @Test public void probeAndOldConnectionCannotStopActiveReceiver()throws Exception{
  RtspControlServer server=new RtspControlServer(0,0,sink);
  ChannelHandler owner=server.new RtspHandler(new AirPlay());
  EmbeddedChannel active=new EmbeddedChannel(owner);
  field(RtspControlServer.class,"owner").set(server,owner);
  MirroringReceiver receiver=new MirroringReceiver(0,new AirPlay(),sink);
  field(RtspControlServer.class,"mirroringReceiver").set(server,receiver);
  EmbeddedChannel probe=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  probe.finishAndReleaseAll();assertFalse(field(MirroringReceiver.class,"stopping").getBoolean(receiver));
  active.finishAndReleaseAll();assertTrue(field(MirroringReceiver.class,"stopping").getBoolean(receiver));
 }
 @Test public void malformedSetupDoesNotReserveTheOnlySession() throws Exception {
  RtspControlServer server=new RtspControlServer(0,0,sink);
  EmbeddedChannel channel=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  channel.writeInbound(new io.netty.handler.codec.http.DefaultFullHttpRequest(
    io.netty.handler.codec.rtsp.RtspVersions.RTSP_1_0,io.netty.handler.codec.rtsp.RtspMethods.SETUP,"rtsp://receiver/session",
    io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{1,2,3})));
  io.netty.handler.codec.http.FullHttpResponse response=channel.readOutbound();
  try {
   assertEquals(400,response.status().code());
   assertNull("invalid SETUP must not lock out subsequent senders",field(RtspControlServer.class,"owner").get(server));
  } finally {response.release();channel.finishAndReleaseAll();}
 }
 @Test public void stopUnblocksAMirroringAccept() throws Exception {
  MirroringReceiver receiver=new MirroringReceiver(0,new AirPlay(),sink);
  receiver.open();
  Thread worker=new Thread(receiver);worker.start();
  receiver.stop();worker.join(3500);
  assertFalse("receiver must terminate even when stopped before accept",worker.isAlive());
 }
 private static int setup(EmbeddedChannel channel) {
  channel.writeInbound(new io.netty.handler.codec.http.DefaultFullHttpRequest(
    io.netty.handler.codec.rtsp.RtspVersions.RTSP_1_0,io.netty.handler.codec.rtsp.RtspMethods.SETUP,"rtsp://receiver/session",
    io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{1,2,3})));
  io.netty.handler.codec.http.FullHttpResponse response=channel.readOutbound();
  try {return response.status().code();} finally {response.release();}
 }

 @Test public void secondSenderWaitsForDisconnectAndFailedSetupReleasesOwnership() {
  RtspControlServer server=new RtspControlServer(0,0,sink);
  AirPlay valid=new AirPlay() {
   @Override public com.github.serezhka.jap2lib.rtsp.MediaStreamInfo rtspGetMediaStreamInfo(java.io.InputStream in){return null;}
   @Override public void rtspSetupEncryption(java.io.InputStream in){}
  };
  EmbeddedChannel first=new EmbeddedChannel(server.new RtspHandler(valid));
  EmbeddedChannel probe=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  EmbeddedChannel next=new EmbeddedChannel(server.new RtspHandler(valid));
  try {
   assertEquals(200,setup(first));
   assertEquals(453,setup(probe));
   assertEquals(453,setup(next));
   first.close();
   assertEquals(400,setup(probe));
   assertEquals(200,setup(next));
   probe.close();
   assertEquals(200,setup(next));
  } finally {
   first.finishAndReleaseAll();probe.finishAndReleaseAll();next.finishAndReleaseAll();
  }
 }
}
