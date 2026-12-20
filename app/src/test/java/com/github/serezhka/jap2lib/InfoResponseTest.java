package com.github.serezhka.jap2lib;
import com.dd.plist.*;
import java.io.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class InfoResponseTest {
 @Test public void displayRefreshRateIsAFramePeriodInSeconds() throws Exception {
  ByteArrayOutputStream bytes=new ByteArrayOutputStream();
  new Pairing().info(bytes);
  NSDictionary info=(NSDictionary)PropertyListParser.parse(bytes.toByteArray());
  NSDictionary display=(NSDictionary)((NSArray)info.objectForKey("displays")).objectAtIndex(0);
  assertEquals(1.0/60,((NSNumber)display.objectForKey("refreshRate")).doubleValue(),1e-12);
  assertEquals(60,((NSNumber)display.objectForKey("maxFPS")).intValue());
  assertEquals(1920,((NSNumber)display.objectForKey("widthPixels")).intValue());
  assertEquals(1080,((NSNumber)display.objectForKey("heightPixels")).intValue());
 }
}
