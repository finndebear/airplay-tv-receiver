package com.airplay.android;
import java.lang.reflect.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class VideoLatencyTest {
 @Test public void interactiveModeDoesNotWaitForTvAudio() throws Exception {
  Class<?> type=Class.forName("com.airplay.android.VideoHolder$Frame");
  Constructor<?> ctor=type.getDeclaredConstructor(byte[].class,long.class);ctor.setAccessible(true);
  Method hold=VideoHolder.class.getDeclaredMethod("holdTimeNsLocked",type);hold.setAccessible(true);
  Object frame=ctor.newInstance(new byte[]{0,0,0,1,0x65},1_000_000L);
  try {
   VideoHolder.setLowLatencyMode(false);
   AvSync.onAudioPresenting(System.nanoTime(),800_000L);
   assertTrue((long)hold.invoke(null,frame)>100_000_000L);
   VideoHolder.setLowLatencyMode(true);
   assertEquals(0L,(long)hold.invoke(null,frame));
  } finally { AvSync.reset(); }
 }
 @Test public void recoveryWaitsForIdrRatherThanFeedingBrokenReferences() {
  assertTrue(VideoHolder.isIdr(new byte[]{0,0,0,1,0x65,1}));
  assertFalse(VideoHolder.isIdr(new byte[]{0,0,0,1,0x41,1}));
 }
 @Test public void tcpBurstDoesNotDiscardReferencePictures() throws Exception {
  Class<?> frameType=Class.forName("com.airplay.android.VideoHolder$Frame");
  Constructor<?> ctor=frameType.getDeclaredConstructor(byte[].class,long.class);ctor.setAccessible(true);
  Field pendingField=VideoHolder.class.getDeclaredField("sPending");pendingField.setAccessible(true);
  java.util.Deque<Object> pending=(java.util.Deque<Object>)pendingField.get(null);
  Field configured=VideoHolder.class.getDeclaredField("sConfigured");configured.setAccessible(true);
  Field awaiting=VideoHolder.class.getDeclaredField("sAwaitingIdr");awaiting.setAccessible(true);
  Field output=VideoHolder.class.getDeclaredField("sLastOutputNs");output.setAccessible(true);
  VideoHolder.setLowLatencyMode(true);
  try {
   pending.clear(); configured.setBoolean(null,true); awaiting.setBoolean(null,false);
   output.setLong(null,System.nanoTime());
   Field byteCount=VideoHolder.class.getDeclaredField("sPendingBytes");byteCount.setAccessible(true);byteCount.setLong(null,20);
   for(int i=0;i<4;i++) pending.add(ctor.newInstance(new byte[]{0,0,0,1,0x41},1L));
   VideoHolder.onVideoData(new byte[]{0,0,0,1,0x41},2L);
   assertEquals(5,pending.size());
   assertEquals(25,byteCount.getLong(null));
   assertFalse(awaiting.getBoolean(null));
   VideoHolder.setLowLatencyMode(false);
   assertEquals("Changing sync policy must keep reference pictures",5,pending.size());
   assertFalse(awaiting.getBoolean(null));
  } finally {
   pending.clear();configured.setBoolean(null,false);awaiting.setBoolean(null,true);
   Field bytes=VideoHolder.class.getDeclaredField("sPendingBytes");bytes.setAccessible(true);bytes.setLong(null,0);
   VideoHolder.setLowLatencyMode(true);
  }
 }
}
