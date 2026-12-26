package com.github.serezhka.jap2lib;
import com.dd.plist.*;
import java.io.*;
import org.junit.Test;
import java.util.Map;
import com.github.serezhka.jap2lib.rtsp.AudioStreamInfo.AudioFormat;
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

 @Test public void bonjourAndInfoMatchSupportedStreams() throws Exception {
  AirPlayBonjour service = new AirPlayBonjour("TV", "1234567890AB");
  Map<String, String> air = service.airPlayMDNSProps(), raop = service.airTunesMDNSProps();
  NSDictionary info = (NSDictionary) PropertyListParser.parse(Pairing.serverInfo());
  assertEquals(air.get("features"), raop.get("ft"));
  String[] bits = air.get("features").split(",");
  assertEquals(Long.decode(bits[0]) | (Long.decode(bits[1]) << 32),
      ((NSNumber) info.objectForKey("features")).longValue());
  assertEquals(air.get("pi"), info.objectForKey("pi").toString());
  assertEquals(air.get("model"), info.objectForKey("model").toString());
  assertEquals(air.get("model"), raop.get("am"));
  assertEquals(air.get("srcvers"), info.objectForKey("sourceVersion").toString());
  assertEquals(air.get("srcvers"), raop.get("vs"));
  assertEquals("3", raop.get("cn"));
  assertEquals("UDP", raop.get("tp"));
  long mask = 0;
  for (AudioFormat format : AudioFormat.values()) {
   if (format.isAacEld()) mask |= format.code();
  }
  NSArray streams = (NSArray) info.objectForKey("audioFormats");
  assertEquals(2, streams.count());
  for (NSObject record : streams.getArray()) {
   NSDictionary stream = (NSDictionary) record;
   assertEquals(mask, ((NSNumber) stream.objectForKey("audioOutputFormats")).longValue());
   assertEquals(mask, ((NSNumber) stream.objectForKey("audioInputFormats")).longValue());
  }
 }
}
