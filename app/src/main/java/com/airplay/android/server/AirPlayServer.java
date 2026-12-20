package com.airplay.android.server;

import android.util.Log;

import com.airplay.android.VideoCallbackInterface;
import com.github.serezhka.jap2lib.AirPlayBonjour;

public class AirPlayServer {
    private static final String TAG = "AirPlayServer";

    private final AirPlayBonjour airPlayBonjour;
    private final RtspControlServer controlServer;
    private final int airPlayPort;
    private final int airTunesPort;

    public AirPlayServer(String serverName, String deviceId, int airPlayPort, int airTunesPort,
                         VideoCallbackInterface callback) {
        this.airPlayPort = airPlayPort;
        this.airTunesPort = airTunesPort;
        this.airPlayBonjour = new AirPlayBonjour(serverName, deviceId);
        this.controlServer = new RtspControlServer(airPlayPort, airTunesPort, callback);
    }

    public void start() throws Exception {
        Log.i(TAG, "Starting AirPlay Bonjour...");
        try {
            controlServer.start();
            airPlayBonjour.start(airPlayPort, airTunesPort);
        } catch (Exception | LinkageError e) {
            stop();
            throw e;
        }
    }

    public void stop() {
        Log.i(TAG, "Stopping AirPlay server...");
        try { airPlayBonjour.stop(); } catch (Exception e) { Log.w(TAG, "Error stopping bonjour", e); }
        controlServer.stop();
    }
}
