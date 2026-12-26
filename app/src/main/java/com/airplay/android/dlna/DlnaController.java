package com.airplay.android.dlna;

import android.os.Handler;
import android.os.Looper;
import com.airplay.android.PlaybackSession;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Serializes SOAP and remote commands. Only the main thread touches a player. */
public final class DlnaController {
    public static final String STATE_STOPPED = "STOPPED";
    public static final String STATE_PLAYING = "PLAYING";
    public static final String STATE_PAUSED = "PAUSED_PLAYBACK";
    public static final String STATE_TRANSITIONING = "TRANSITIONING";

    public interface Player {
        void onPlay(String uri, String title, long generation, boolean paused);
        void onPauseRequested();
        void onResumeRequested();
        void onStopRequested();
        void onSeek(long positionMs);
        void onVolume(int percent);
    }

    public interface Host {
        void active(boolean active);
        void launch(String title);
        boolean approve(String address);
    }

    static final class Snapshot {
        final String uri, transport;
        final boolean error;
        final long position, duration, generation;

        Snapshot(DlnaController c) {
            uri = c.uri;
            transport = c.transport;
            error = c.error;
            position = c.position;
            duration = c.duration;
            generation = c.generation;
        }
    }

    private static final DlnaController INSTANCE = new DlnaController();
    private static final Pattern TITLE = Pattern.compile("<dc:title>(.*?)</dc:title>", Pattern.DOTALL);
    private static final Pattern TIME = Pattern.compile("([0-9]+):([0-5]?[0-9]):([0-5]?[0-9])(?:\\.([0-9]+))?");
    private final Handler main = new Handler(Looper.getMainLooper());
    private Host host;
    private Player player;
    private String uri = "", title = "", transport = STATE_STOPPED;
    private boolean owns, paused, launching, error, muted, closing, appliedPause;
    private int volume = 100;
    private float focus = 1;
    private long position, duration, generation, pendingSeek = -1;
    private long appliedGeneration = -1;
    private final Runnable timeout = () -> {
        synchronized (this) {
            if (launching && player == null) {
                onStopPlayback();
                error = true;
            }
        }
    };

    public static DlnaController get() { return INSTANCE; }
    synchronized Snapshot snapshot() { return new Snapshot(this); }
    public synchronized void setHost(Host value) { host = value; }
    synchronized boolean approved(String address) { return host != null && host.approve(address); }

    private void release() {
        launching = false;
        main.removeCallbacks(timeout);
        if (!owns) return;
        owns = false;
        PlaybackSession.get().release(this);
        if (host != null) host.active(false);
    }

    public void attachPlayer(Player next) {
        long version;
        synchronized (this) {
            version = generation;
            if (owns && !closing && !STATE_STOPPED.equals(transport)) {
                launching = false;
                main.removeCallbacks(timeout);
                player = next;
                appliedGeneration = -1;
            } else {
                main.post(next::onStopRequested);
                return;
            }
        }
        apply(next, version);
    }

    public synchronized void detachPlayer(Player old) {
        if (old != player) return;
        player = null;
        closing = false;
        transport = STATE_STOPPED;
        generation++;
        release();
    }

    public synchronized boolean onSetUri(String next, String metadata) {
        if (!PlaybackSession.get().availableTo(this)) return false;
        boolean active = !STATE_STOPPED.equals(transport);
        uri = next;
        Matcher m = TITLE.matcher(metadata == null ? "" : metadata);
        title = m.find() ? m.group(1).trim().replace("&amp;", "&") : "";
        position = duration = 0;
        pendingSeek = -1;
        error = false;
        generation++;
        if (active) {
            transport = paused ? STATE_PAUSED : STATE_TRANSITIONING;
            dispatch();
        } else if (player != null) dispatch();
        return true;
    }

    public synchronized boolean onPlay() {
        if (closing || uri.isEmpty() || !PlaybackSession.get().acquire(this)) return false;
        if (!owns && host != null) host.active(true);
        owns = true;
        error = paused = false;
        if (!STATE_PLAYING.equals(transport)) transport = STATE_TRANSITIONING;
        dispatch();
        return true;
    }

    public synchronized boolean onPause() {
        if (!owns || STATE_STOPPED.equals(transport)) return false;
        paused = true;
        transport = STATE_PAUSED;
        dispatch();
        return true;
    }

    public synchronized void onStopPlayback() {
        generation++;
        transport = STATE_STOPPED;
        paused = false;
        pendingSeek = -1;
        position = 0;
        if (player == null) release();
        else dispatch(); // retain the screen until native teardown finishes
    }

    public synchronized void onSeek(long ms) { pendingSeek = ms; dispatch(); }
    public synchronized void onVolume(int percent) { volume = Math.max(0, Math.min(100, percent)); dispatch(); }
    public synchronized void focus(float value) { focus = value; dispatch(); }
    synchronized void mute(boolean value) { muted = value; dispatch(); }
    synchronized boolean muted() { return muted; }
    synchronized int volume() { return volume; }

    private void dispatch() {
        long version = generation;
        Player target = player;
        main.post(() -> apply(target, version));
    }

    /** Snapshot on the main thread. Native player calls must never block SOAP reads. */
    private void apply(Player target, long version) {
        Host launch;
        String nextUri, label;
        boolean stop, load, pause, changePause;
        int level;
        long seek;
        synchronized (this) {
            if (version != generation || target != player || closing) return;
            stop = STATE_STOPPED.equals(transport);
            if (target == null) {
                if (stop || launching || host == null) return;
                launching = true;
                main.postDelayed(timeout, 30000);
            }
            closing = stop;
            launch = host;
            label = title;
            nextUri = uri;
            pause = paused;
            level = muted ? 0 : Math.round(volume * focus);
            load = appliedGeneration != generation;
            changePause = load || appliedPause != pause;
            if (target != null) {
                appliedPause = pause;
                appliedGeneration = version;
            }
            seek = pendingSeek;
            if (target != null) pendingSeek = -1;
        }
        if (target == null) {
            launch.launch(label);
        } else if (stop) {
            target.onStopRequested();
        } else {
            target.onVolume(level);
            if (load) target.onPlay(nextUri, label, version, pause);
            if (!current(target, version)) return;
            if (seek >= 0) target.onSeek(seek);
            if (changePause) {
                if (pause) target.onPauseRequested();
                else target.onResumeRequested();
            }
        }
    }

    synchronized boolean current(Player p, long version) { return p == player && generation == version; }

    synchronized void started(Player p, long version, long length) {
        if (!current(p, version)) return;
        duration = Math.max(0, length);
        transport = paused ? STATE_PAUSED : STATE_PLAYING;
    }

    synchronized void progress(Player p, long version, long ms, long length) {
        if (!current(p, version)) return;
        position = Math.max(0, ms);
        if (length > 0) duration = length;
    }

    synchronized void ended(Player p, long version, boolean failure) {
        if (current(p, version)) {
            error = failure;
            onStopPlayback();
        }
    }

    public static String formatClock(long ms) {
        long seconds = Math.max(0, ms) / 1000;
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    public static long parseClock(String input) {
        if (input == null) return -1;
        Matcher m = TIME.matcher(input.trim());
        if (!m.matches()) return -1;
        try {
            long base = Math.multiplyExact(Long.parseLong(m.group(1)), 3600000L);
            String fraction = m.group(4) == null ? "000" : (m.group(4) + "000").substring(0, 3);
            return Math.addExact(base, Long.parseLong(m.group(2)) * 60000L
                    + Long.parseLong(m.group(3)) * 1000L + Long.parseLong(fraction));
        } catch (NumberFormatException | ArithmeticException invalid) { return -1; }
    }
}
