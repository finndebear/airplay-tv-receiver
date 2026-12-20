package com.airplay.android.server;
import org.junit.Test;
import static org.junit.Assert.*;
public class RtpPacketHistoryTest {
 @Test public void firstZeroPacketAndRepeatedCopiesAreDistinguished(){
  RtpPacketHistory h=new RtpPacketHistory();assertTrue(h.markNew(0,0,0));assertFalse(h.markNew(0,0,0));
 }
 @Test public void outOfOrderCopiesAreFilteredWithoutRejectingNewPackets(){
  RtpPacketHistory h=new RtpPacketHistory();assertTrue(h.markNew(100,480,0));assertTrue(h.markNew(102,1440,0));assertTrue(h.markNew(101,960,0));assertFalse(h.markNew(100,480,0));assertFalse(h.markNew(101,960,0));
 }
 @Test public void timestampAndFlushGenerationPreventFalseDuplicates(){
  RtpPacketHistory h=new RtpPacketHistory();assertTrue(h.markNew(5,100,0));assertTrue(h.markNew(5,100,1));assertTrue(h.markNew(5,200,1));
 }
 @Test public void sequenceWrapAndHistorySlotReuseRemainBounded(){
  RtpPacketHistory h=new RtpPacketHistory();for(int i=0;i<70000;i++)assertTrue(h.markNew(i&65535,i*480L,0));assertFalse(h.markNew(69999&65535,69999*480L,0));
 }
}
