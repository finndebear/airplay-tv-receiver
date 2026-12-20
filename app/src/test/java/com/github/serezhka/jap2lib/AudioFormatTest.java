package com.github.serezhka.jap2lib;
import com.github.serezhka.jap2lib.rtsp.AudioStreamInfo.AudioFormat;
import org.junit.Test;
import static org.junit.Assert.*;
public class AudioFormatTest {
 @Test public void monoFormatsAboveSignedIntegerRangeRemainPositive() {
  assertEquals(AudioFormat.AAC_ELD_44100_1, AudioFormat.fromCode(0x80000000L));
  assertEquals(AudioFormat.AAC_ELD_48000_1, AudioFormat.fromCode(0x100000000L));
  assertEquals(48000, AudioFormat.AAC_ELD_48000_1.sampleRate);
  assertEquals(1, AudioFormat.AAC_ELD_48000_1.channels);
 }
}
