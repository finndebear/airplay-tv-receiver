package com.airplay.android;
import android.media.AudioTrack;
import java.lang.reflect.Field;
import org.junit.Test;
import static org.junit.Assert.*;
public class AudioPlayerTest {
 private static class Track extends AudioTrack {
  int calls, zerosBeforeReady, starts, pauses, underruns, requestedBuffer, allowance = Integer.MAX_VALUE;
  Track(){super(3,44100,12,2,4096,1);}
  @Override public int write(byte[] data,int offset,int length,int mode){calls++;if(zerosBeforeReady>0){zerosBeforeReady--;return 0;}int n=Math.min(allowance,length);allowance-=n;return n;}
  @Override public int getPlaybackHeadPosition(){return 0;}
  @Override public void play(){starts++;allowance=Integer.MAX_VALUE;}
  @Override public void pause(){pauses++;}
  @Override public int getUnderrunCount(){return underruns;}
  @Override public int setBufferSizeInFrames(int frames){requestedBuffer=frames;return frames;}
 }
 private static Field field(String name)throws Exception{Field f=AudioPlayer.class.getDeclaredField(name);f.setAccessible(true);return f;}
 private static AudioPlayer player(Track track)throws Exception{
  AudioPlayer p=new AudioPlayer(44100,2,track,System::nanoTime);field("playbackStarted").setBoolean(p,true);return p;
 }
 @Test public void stalledHeadNeverPreventsTheWriteThatRestartsAudioTrack()throws Exception{
  Track t=new Track();AudioPlayer p=player(t);field("framesWritten").setLong(p,100000);
  p.play(new byte[1920],0);
  assertEquals(1,t.calls);assertEquals(100480,field("framesWritten").getLong(p));
 }
 @Test public void fullNativeRingDropsWithoutBlockingOrAdvancingAudioClock()throws Exception{
  Track t=new Track();t.allowance=0;AudioPlayer p=player(t);
  field("anchorFrame").setLong(p,42);field("anchorSenderUs").setLong(p,1234);
  AvSync.onAudioSync(0,100000);
  try{p.play(new byte[1920],0);assertTrue(t.calls>=1);assertEquals(0,field("framesWritten").getLong(p));assertEquals(42,field("anchorFrame").getLong(p));assertEquals(1234,field("anchorSenderUs").getLong(p));assertEquals(1,field("droppedPackets").getLong(p));}
  finally{AvSync.reset();}
 }
 @Test public void partialWriteCountsOnlyAcceptedPcmFrames()throws Exception{
  Track t=new Track();t.allowance=192;AudioPlayer p=player(t);p.play(new byte[1920],0);
  assertTrue(t.calls>=2);assertEquals(48,field("framesWritten").getLong(p));assertEquals(1,field("droppedPackets").getLong(p));
 }
 @Test public void temporarilyFullBufferIsRetriedWithoutDroppingThePacket()throws Exception {
  Track t=new Track();t.zerosBeforeReady=2;AudioPlayer p=player(t);p.play(new byte[1920],0);
  assertEquals(3,t.calls);assertEquals(480,field("framesWritten").getLong(p));assertEquals(0,field("droppedPackets").getLong(p));
 }
 @Test public void partialPrefillStartsPlaybackBeforeWritingTheRestOfThePacket()throws Exception {
  Track t=new Track();AudioPlayer p=player(t);
  field("playbackStarted").setBoolean(p,false);
  field("startFrames").setInt(p,2836);
  field("framesWritten").setLong(p,2400);
  t.allowance=436*4;
  p.play(new byte[480*4],0);
  assertEquals(1,t.starts);assertEquals(2,t.calls);
  assertEquals(2880,field("framesWritten").getLong(p));
  assertEquals(0,field("droppedPackets").getLong(p));
 }
 @Test public void underrunRebuildsTheReserveBeforeResumingWithoutDroppingPcm()throws Exception {
  Track t=new Track();AudioPlayer p=player(t);
  field("framesWritten").setLong(p,100000);field("startFrames").setInt(p,960);
  t.underruns=1;
  p.play(new byte[480*4],0);
  assertEquals(1,t.pauses);assertEquals(0,t.starts);
  assertFalse(field("playbackStarted").getBoolean(p));
  p.play(new byte[480*4],480);
  assertEquals(1,t.pauses);assertEquals(1,t.starts);
  assertEquals(100960,field("framesWritten").getLong(p));
  assertEquals(0,field("droppedPackets").getLong(p));
 }
 @Test public void activeUnderrunGrowsTheReserveButNeverPastCapacity()throws Exception {
  Track t=new Track();AudioPlayer p=player(t);
  field("startFrames").setInt(p,5292);field("maxBufferFrames").setInt(p,6000);
  field("lastPcmNs").setLong(p,System.nanoTime());t.underruns=1;
  p.play(new byte[1920],0);
  assertEquals(6000,t.requestedBuffer);assertEquals(6000,field("startFrames").getInt(p));
 }
 @Test public void resumingAfterNormalSilenceDoesNotGrowTheBuffer()throws Exception {
  Track t=new Track();AudioPlayer p=player(t);
  field("startFrames").setInt(p,5292);field("maxBufferFrames").setInt(p,10584);
  field("lastPcmNs").setLong(p,System.nanoTime()-1_000_000_000L);t.underruns=1;
  p.play(new byte[1920],0);
  assertEquals(0,t.requestedBuffer);assertEquals(5292,field("startFrames").getInt(p));
 }

 @Test public void isolatedSoundIsPaddedOnceAfterDeadline() throws Exception {
  Track track=new Track();long[] now={1};
  AudioPlayer p=new AudioPlayer(44100,2,track,()->now[0]);
  p.play(new byte[1920],0);
  now[0]+=210_000_000L;p.startShortSound();assertEquals(0,track.starts);
  now[0]+=20_000_000L;p.startShortSound();p.startShortSound();
  assertEquals(1,track.starts);assertEquals(8820,field("framesWritten").getLong(p));
 }
 @Test public void stableStreamOnlyReclaimsExtraReserve() throws Exception {
  Track track=new Track();long[] now={1};
  AudioPlayer p=new AudioPlayer(44100,2,track,()->now[0]);
  field("playbackStarted").setBoolean(p,true);field("startFrames").setInt(p,10584);
  for(int i=0;i<2000;i++){p.play(new byte[4],0);now[0]+=400_000_000L;}
  assertEquals(8820,track.requestedBuffer);
 }
}
