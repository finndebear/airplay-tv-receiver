package com.github.serezhka.jap2lib;
import org.junit.Test;
import static org.junit.Assert.*;
import java.util.Arrays;
public class FairPlayRegressionTest {
 @Test public void keyDerivationMatchesKnownResultsForAllModes() {
  String[] expected={"ad6c9a06d983b143733b72b4de936666","accbc44129d23fdb4fb78b8b588bfd46","78fade778ee2b30dddf14b361b44e766","0a6070695211fd796df98de34b8e7656"};
  for(int mode=0;mode<4;mode++) {
   byte[] msg=new byte[164],key=new byte[72],out=new byte[16];
   for(int i=0;i<msg.length;i++)msg[i]=(byte)i;
   for(int i=0;i<key.length;i++)key[i]=(byte)(i*3);
   msg[12]=(byte)mode;new OmgHax().decryptAesKey(msg,key,out);
   StringBuilder hex=new StringBuilder();for(byte b:out)hex.append(String.format("%02x",b));
   assertEquals(expected[mode],hex.toString());
  }
 }
 @Test public void ctrDecryptionIsIndependentOfPayloadBoundaries() throws Exception {
  byte[] data=new byte[103];for(int i=0;i<data.length;i++)data[i]=(byte)i;
  byte[] whole=data.clone();new FairPlayVideoDecryptor(new byte[16],new byte[32],"123").decrypt(whole);
  FairPlayVideoDecryptor fragmented=new FairPlayVideoDecryptor(new byte[16],new byte[32],"123");
  byte[] result=new byte[data.length];int offset=0;
  for(int size:new int[]{17,5,1,16,3,61}) {byte[] part=Arrays.copyOfRange(data,offset,offset+size);fragmented.decrypt(part);System.arraycopy(part,0,result,offset,size);offset+=size;}
  assertArrayEquals(whole,result);
 }
}
