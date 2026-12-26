package com.airplay.android;
import java.lang.reflect.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class VideoLatencyTest {
 private final VideoDecoderSession session = new VideoDecoderSession(System::nanoTime);
 @Test public void interactiveModeDoesNotWaitForTvAudio() throws Exception {
  VideoDecoderSession.Frame frame = new VideoDecoderSession.Frame(
      new byte[]{0,0,0,1,0x65}, 1_000_000L, System.nanoTime());
  try {
   session.setLowLatencyMode(false);
   AvSync.onAudioPresenting(System.nanoTime(),800_000L);
   assertTrue(session.holdTimeNsLocked(frame)>100_000_000L);
   session.setLowLatencyMode(true);
   assertEquals(0L,session.holdTimeNsLocked(frame));
  } finally { AvSync.reset(); }
 }
 @Test public void recoveryWaitsForIdrRatherThanFeedingBrokenReferences() {
  assertTrue(VideoDecoderSession.isIdr(new byte[]{0,0,0,1,0x65,1}));
  assertFalse(VideoDecoderSession.isIdr(new byte[]{0,0,0,1,0x41,1}));
 }
 @Test public void tcpBurstDoesNotDiscardReferencePictures() throws Exception {
  Field pendingField=VideoDecoderSession.class.getDeclaredField("sPending");pendingField.setAccessible(true);
  java.util.Deque<Object> pending=(java.util.Deque<Object>)pendingField.get(session);
  Field configured=VideoDecoderSession.class.getDeclaredField("sConfigured");configured.setAccessible(true);
  Field awaiting=VideoDecoderSession.class.getDeclaredField("sAwaitingIdr");awaiting.setAccessible(true);
  Field output=VideoDecoderSession.class.getDeclaredField("sLastOutputNs");output.setAccessible(true);
  session.setLowLatencyMode(true);
  try {
   pending.clear(); configured.setBoolean(session,true); awaiting.setBoolean(session,false);
   output.setLong(session,System.nanoTime() - 10_000_000_000L); // after a static desktop
   Field byteCount=VideoDecoderSession.class.getDeclaredField("sPendingBytes");byteCount.setAccessible(true);byteCount.setLong(session,20);
   for(int i=0;i<4;i++) pending.add(new VideoDecoderSession.Frame(new byte[]{0,0,0,1,0x41},1L,System.nanoTime()));
   session.onVideoData(new byte[]{0,0,0,1,0x41},2L);
   assertEquals(5,pending.size());
   assertEquals(25,byteCount.getLong(session));
   assertFalse(awaiting.getBoolean(session));
   session.setLowLatencyMode(false);
   assertEquals("Changing sync policy must keep reference pictures",5,pending.size());
   assertFalse(awaiting.getBoolean(session));
  } finally {
   pending.clear();configured.setBoolean(session,false);awaiting.setBoolean(session,true);
   Field bytes=VideoDecoderSession.class.getDeclaredField("sPendingBytes");bytes.setAccessible(true);bytes.setLong(session,0);
   session.setLowLatencyMode(true);
  }
 }
}
