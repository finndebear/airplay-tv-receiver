package com.airplay.android;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReceiverSettingsTest {
    @Test public void raopNameFitsOneDnsLabelWithoutSplittingCodePoints() {
        String name = ReceiverSettings.name("ТВ".repeat(12) + "📺");
        assertEquals(48, name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertEquals("TV", ReceiverSettings.name(" T\nV\t"));
    }

    @Test public void delayIsLimitedAndInvalidInputIsNeutral() {
        assertEquals(500, ReceiverSettings.delay("900"));
        assertEquals(-500, ReceiverSettings.delay("-999"));
        assertEquals(0, ReceiverSettings.delay("invalid"));
    }
}
