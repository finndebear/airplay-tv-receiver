package com.github.serezhka.jap2lib;
import java.io.*;
import java.lang.reflect.Field;
import org.junit.Test;
import static org.junit.Assert.*;
public class PairingStateTest {
 @Test public void failedRetryCannotInheritApprovalFromAnEarlierHandshake() throws Exception {
  Pairing pairing=new Pairing();
  Field verified=Pairing.class.getDeclaredField("pairVerified");verified.setAccessible(true);verified.setBoolean(pairing,true);
  Field peer=Pairing.class.getDeclaredField("edTheirs");peer.setAccessible(true);peer.set(pairing,new byte[32]);
  assertNotNull(pairing.senderIdentity());
  try {pairing.pairVerify(new ByteArrayInputStream(new byte[]{1,0,0,0,1}),new ByteArrayOutputStream());fail("truncated peer key must be rejected");}
  catch(EOFException expected){}
  assertFalse(pairing.isPairVerified());
  assertNull("unverified key must never be accepted as an approved identity",pairing.senderIdentity());
 }
 @Test public void secondPhaseRequiresACompleteFirstPhase() throws Exception {
  try {new Pairing().pairVerify(new ByteArrayInputStream(new byte[68]),new ByteArrayOutputStream());fail();}
  catch(IOException expected){}
 }
}
