package com.airplay.android;
import org.junit.Test;
import static org.junit.Assert.*;
public class VideoGeometryTest {
 @Test public void fullHdAndUltraSharpFillSixteenByNine() {
  assertArrayEquals(new int[]{1920,1080},VideoGeometry.fit(1920,1080,1920,1080));
  assertArrayEquals(new int[]{1920,1080},VideoGeometry.fit(3840,2160,1920,1080));
  assertArrayEquals(new int[]{3840,2160},VideoGeometry.fit(2560,1440,3840,2160));
 }
 @Test public void macAndPortraitPicturesRemainEntirelyVisible() {
  assertArrayEquals(new int[]{1728,1080},VideoGeometry.fit(1680,1050,1920,1080));
  assertArrayEquals(new int[]{608,1080},VideoGeometry.fit(1080,1920,1920,1080));
 }
}
