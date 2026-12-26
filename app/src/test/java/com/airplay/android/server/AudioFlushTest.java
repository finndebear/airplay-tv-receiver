package com.airplay.android.server;

import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlay;
import java.lang.reflect.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class AudioFlushTest {
 @Test public void pcmAlreadyPolledBeforeFlushCannotReachTheNewTrack() throws Exception {
  int[] played={0};
  VideoCallbackInterface sink=new VideoCallbackInterface(){
   public void onVideo(byte[] b,long p){} public void onVideoFormat(int w,int h){}
   public void onAudio(byte[] b,long p){played[0]++;} public void onAudioFormat(int s,int c){}
   public void onSpsPps(byte[] b){}
  };
  AudioReceiver receiver=new AudioReceiver(new AirPlay(),sink,44100,2,null,null);
  Class<?> type=Class.forName("com.airplay.android.server.AudioReceiver$PcmFrame");
  Constructor<?> ctor=type.getDeclaredConstructor(byte[].class,long.class,int.class);ctor.setAccessible(true);
  Object old=ctor.newInstance(new byte[4],1L,0);
  Method deliver=AudioReceiver.class.getDeclaredMethod("deliverPcm",type);deliver.setAccessible(true);
  receiver.flush();
  deliver.invoke(receiver,old);
  assertEquals(0,played[0]);
  deliver.invoke(receiver,ctor.newInstance(new byte[4],2L,1));
  assertEquals(1,played[0]);
 }
}
