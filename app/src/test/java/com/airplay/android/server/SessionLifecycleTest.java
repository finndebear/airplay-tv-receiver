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
  Class<?> type=Class.forName("com.airplay.android.server.RtspControlServer$RtspHandler");
  Constructor<?> ctor=type.getDeclaredConstructor(RtspControlServer.class,AirPlay.class);ctor.setAccessible(true);
  ChannelHandler owner=(ChannelHandler)ctor.newInstance(server,new AirPlay());
  EmbeddedChannel active=new EmbeddedChannel(owner);
  field(RtspControlServer.class,"owner").set(server,owner);
  MirroringReceiver receiver=new MirroringReceiver(0,new AirPlay(),sink);
  field(RtspControlServer.class,"mirroringReceiver").set(server,receiver);
  EmbeddedChannel probe=new EmbeddedChannel((ChannelHandler)ctor.newInstance(server,new AirPlay()));
  probe.finishAndReleaseAll();assertFalse(field(MirroringReceiver.class,"stopping").getBoolean(receiver));
  active.finishAndReleaseAll();assertTrue(field(MirroringReceiver.class,"stopping").getBoolean(receiver));
 }
 @Test public void malformedSetupDoesNotReserveTheOnlySession() throws Exception {
  RtspControlServer server=new RtspControlServer(0,0,sink);
  Class<?> type=Class.forName("com.airplay.android.server.RtspControlServer$RtspHandler");
  Constructor<?> ctor=type.getDeclaredConstructor(RtspControlServer.class,AirPlay.class);ctor.setAccessible(true);
  EmbeddedChannel channel=new EmbeddedChannel((ChannelHandler)ctor.newInstance(server,new AirPlay()));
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
 @Test public void dlnaBlocksAirPlayAndAnInvalidRetryReleasesItsReservation() throws Exception {
  Object dlna=new Object(), next=new Object();
  assertTrue(PlaybackSession.get().acquire(dlna));
  RtspControlServer server=new RtspControlServer(0,0,sink);
  Class<?> type=Class.forName("com.airplay.android.server.RtspControlServer$RtspHandler");
  Constructor<?> ctor=type.getDeclaredConstructor(RtspControlServer.class,AirPlay.class);ctor.setAccessible(true);
  EmbeddedChannel channel=new EmbeddedChannel((ChannelHandler)ctor.newInstance(server,new AirPlay()));
  try {
   for(int expected:new int[]{453,400}) {
    channel.writeInbound(new io.netty.handler.codec.http.DefaultFullHttpRequest(
     io.netty.handler.codec.rtsp.RtspVersions.RTSP_1_0,io.netty.handler.codec.rtsp.RtspMethods.SETUP,"rtsp://receiver/session",
     io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{1,2,3})));
    io.netty.handler.codec.http.FullHttpResponse response=channel.readOutbound();
    try {assertEquals(expected,response.status().code());}
    finally {response.release();}
    PlaybackSession.get().release(dlna);
   }
   assertTrue(PlaybackSession.get().acquire(next));
  } finally {
   channel.finishAndReleaseAll();PlaybackSession.get().release(dlna);PlaybackSession.get().release(next);
  }
 }
}
