package com.airplay.android.server;
import com.airplay.android.*;
import com.github.serezhka.jap2lib.AirPlay;
import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.dd.plist.BinaryPropertyListWriter;
import io.netty.channel.*;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.rtsp.RtspMethods;
import io.netty.handler.codec.rtsp.RtspVersions;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.TimeUnit;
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
 private static int request(EmbeddedChannel channel, HttpMethod method, NSDictionary body) throws Exception {
  ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  if (body != null) BinaryPropertyListWriter.write(bytes, body);
  channel.writeInbound(new DefaultFullHttpRequest(RtspVersions.RTSP_1_0, method,
    "rtsp://receiver/session", io.netty.buffer.Unpooled.wrappedBuffer(bytes.toByteArray())));
  FullHttpResponse response = channel.readOutbound();
  try { return response.status().code(); } finally { response.release(); }
 }

 private static NSDictionary streams(int... types) {
  NSDictionary body = new NSDictionary();
  NSArray list = new NSArray(types.length);
  for (int i = 0; i < types.length; i++) {
   NSDictionary stream = new NSDictionary();
   stream.put("type", types[i]);
   list.setValue(i, stream);
  }
  body.put("streams", list);
  return body;
 }

 private static int setup(EmbeddedChannel channel) throws Exception {
  NSDictionary body = new NSDictionary();
  body.put("ekey", new byte[72]);
  body.put("eiv", new byte[16]);
  return request(channel, RtspMethods.SETUP, body);
 }

 @Test public void secondSenderWaitsForDisconnectAndFailedSetupReleasesOwnership() throws Exception {
  RtspControlServer server=new RtspControlServer(0,0,sink);
  EmbeddedChannel first=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  EmbeddedChannel probe=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  EmbeddedChannel next=new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  try {
   assertEquals(200,setup(first));
   assertEquals(453,request(probe, RtspMethods.SETUP, streams(111)));
   assertEquals(453,setup(next));
   first.close();
   assertEquals(400,request(probe, RtspMethods.SETUP, streams(111)));
   assertEquals(400,request(probe, RtspMethods.SETUP, new NSDictionary()));
   assertEquals(200,setup(next));
   probe.close();
   assertEquals(200,setup(next));
  } finally {
   first.finishAndReleaseAll();probe.finishAndReleaseAll();next.finishAndReleaseAll();
  }
 }

 @Test public void teardownReleasesExactlyTheListedStreamsInEitherOrder() throws Exception {
  for (int[] types : new int[][]{{110}, {96}, {110, 96}, {103, 110}}) {
   RtspControlServer server = new RtspControlServer(0, 0, sink);
   EmbeddedChannel active = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
   EmbeddedChannel next = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
   try {
    assertEquals(200, setup(active));
    field(RtspControlServer.class, "mirroringReceiver").set(server, new MirroringReceiver(0, new AirPlay(), sink));
    field(RtspControlServer.class, "audioReceiver").set(server, new AudioReceiver(new AirPlay(), sink, 44100, 2, null, null));
    assertEquals(200, request(active, RtspMethods.TEARDOWN, streams(types)));
    assertEquals(types.length == 1 && types[0] == 96, field(RtspControlServer.class, "mirroringReceiver").get(server) != null);
    assertEquals(types.length == 1 && types[0] == 110, field(RtspControlServer.class, "audioReceiver").get(server) != null);
    if (types.length == 1) {
     assertEquals(453, setup(next));
     assertEquals(200, request(active, RtspMethods.TEARDOWN, null));
    }
    assertEquals(200, setup(next));
   } finally { active.finishAndReleaseAll(); next.finishAndReleaseAll(); }
  }
 }

 @Test public void anIdleDisconnectDoesNotReplaceTheVideoSession() throws Exception {
  Field session = field(VideoHolder.class, "session");
  Object original = session.get(null);
  RtspControlServer server = new RtspControlServer(0, 0, sink);
  EmbeddedChannel channel = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  try { assertEquals(200, setup(channel)); }
  finally { channel.finishAndReleaseAll(); server.stop(); }
  assertSame(original, session.get(null));
 }

 @Test public void inactiveHandlerCancelsInitialAndRescheduledIdleChecks() {
  for (int seconds : new int[]{0, 15}) {
   RtspControlServer server = new RtspControlServer(0, 0, sink);
   EmbeddedChannel channel = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
   try {
    channel.freezeTime();
    channel.advanceTimeBy(seconds, TimeUnit.SECONDS);
    assertTrue(channel.runScheduledPendingTasks() > 0);
    channel.pipeline().fireChannelInactive();
    assertEquals(-1, channel.runScheduledPendingTasks());
   } finally { channel.finishAndReleaseAll(); }
  }
 }

 @Test public void busyReceiverDoesNotPromptForAnotherSender() throws Exception {
  int[] approvals = {0};
  VideoCallbackInterface approval = new VideoCallbackInterface() {
   public boolean approveSender(String identity, String address) { return ++approvals[0] == 1; }
   public void onVideo(byte[] bytes, long pts) {}
   public void onVideoFormat(int width, int height) {}
   public void onSpsPps(byte[] bytes) {}
   public void onAudio(byte[] bytes, long pts) {}
   public void onAudioFormat(int rate, int channels) {}
  };
  RtspControlServer server = new RtspControlServer(0, 0, approval);
  EmbeddedChannel owner = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  EmbeddedChannel next = new EmbeddedChannel(server.new RtspHandler(new AirPlay()));
  try {
   assertEquals(200, setup(owner));
   assertEquals(453, setup(next));
   assertEquals(1, approvals[0]);
   owner.close();
   assertEquals(403, setup(next));
   assertEquals(2, approvals[0]);
   assertNull(field(RtspControlServer.class, "owner").get(server));
  } finally { owner.finishAndReleaseAll(); next.finishAndReleaseAll(); }
 }
}
