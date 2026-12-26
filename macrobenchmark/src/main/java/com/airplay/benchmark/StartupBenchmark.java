package com.airplay.benchmark;

import android.content.Intent;
import androidx.benchmark.macro.CompilationMode;
import androidx.benchmark.macro.StartupMode;
import androidx.benchmark.macro.StartupTimingMetric;
import androidx.benchmark.macro.TraceSectionMetric;
import androidx.benchmark.macro.junit4.MacrobenchmarkRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.Until;
import java.util.Arrays;
import kotlin.Unit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class StartupBenchmark {
    private static final String APP = "com.airplay.android.benchmark";
    @Rule public final MacrobenchmarkRule rule = new MacrobenchmarkRule();

    @Test public void coldWithoutProfile() { cold(new CompilationMode.None()); }
    @Test public void coldWithProfile() { cold(new CompilationMode.Partial()); }

    private void cold(CompilationMode mode) {
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        rule.measureRepeated(APP, Arrays.asList(new StartupTimingMetric(),
                new TraceSectionMetric("receiverFirstFrame", TraceSectionMetric.Mode.First.INSTANCE)),
                mode, StartupMode.COLD, 10,
                scope -> { scope.pressHome(0); return Unit.INSTANCE; },
                scope -> {
                    scope.startActivityAndWait(new Intent(Intent.ACTION_MAIN)
                            .setClassName(APP, "com.airplay.android.FrameBenchmarkActivity"));
                    if (!device.wait(Until.hasObject(By.desc("frame rendered")), 10000L)) {
                        throw new AssertionError("No decoded 1080p frame reached the surface");
                    }
                    return Unit.INSTANCE;
                });
    }
}
