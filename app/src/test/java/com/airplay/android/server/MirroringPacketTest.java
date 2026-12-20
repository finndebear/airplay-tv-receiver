package com.airplay.android.server;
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
}
