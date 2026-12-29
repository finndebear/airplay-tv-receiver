package com.airplay.android;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReceiverManagerTest {
    @Test public void alreadyDispatchedRefreshCannotRunInPlaceOfItsReplacement() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        // Return "stopped" at the first settings check so the test never opens the network.
        SharedPreferences settings = (SharedPreferences) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    assertEquals("getBoolean", method.getName());
                    assertEquals("stopped", args[0]);
                    checks.incrementAndGet();
                    return true;
                });
        Context context = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return settings; }
        };
        ReceiverManager manager = new ReceiverManager(context, null, null);
        var field = ReceiverManager.class.getDeclaredField("WORK");
        field.setAccessible(true);
        ScheduledThreadPoolExecutor work = (ScheduledThreadPoolExecutor) field.get(null);
        Thread worker = work.submit(Thread::currentThread).get(3, TimeUnit.SECONDS);
        try {
            synchronized (manager) {
                manager.refresh();
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (worker.getState() != Thread.State.BLOCKED && System.nanoTime() < limit) Thread.sleep(1);
                assertEquals(Thread.State.BLOCKED, worker.getState());
                manager.refresh();
            }
            work.schedule(() -> {}, 250, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS);
            assertEquals(1, checks.get());
        } finally {
            manager.close();
        }
    }
}
