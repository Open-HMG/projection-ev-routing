package com.google.android.projection.protocol;

import android.util.Log;

/**
 * The battery level, range and odometer for Android Auto apps on the phone (A Better
 * Route Planner and others read them through the Car App Library's CarInfo: energy
 * level and mileage). Android Auto carries them as the fuel sensor (6: level %, range,
 * low warning) and the odometer sensor (5), which GPM's SensorSource can send
 * (reportFuelData, reportOdometerData) but never offers. Both are types the stock
 * library already accepts (1..21), so this needs no library patch.
 *
 * Every PERIOD_MS while a session runs: the displayed state of charge (HEV
 * DISPLAY_SOC, 0.5% steps), the range the cluster shows (EvCar.rangeKm: the navigation
 * battery packet's DTE, km, or HEV ADDED_DIST_DATC_OFF below CAN database generation 2)
 * and the odometer (HEV ODOMETER, 0.1 km). A value that can't be
 * read isn't sent; a fuel report waits for the state of charge.
 */
final class LiveData {
    private static final String TAG = "EvLiveData";
    static final int SENSOR_ODOMETER = 5, SENSOR_FUEL = 6;
    private static final int PERIOD_MS = 5000;
    private static final long MAX_AGE_MS = 1500;   // reuse EvDriveLog's and the sender's reads
    private static final int HEV_DISPLAY_SOC = 0x19, HEV_ODOMETER = 0x1f;
    /** the car warns about a low battery around here (%) */
    static final int LOW_PCT = 10;

    /** where the readings go: GPM's SensorSource */
    interface Out {
        /** rangeMeters -1: unknown (left out of the message, not sent as 0) */
        void fuel(int percent, int rangeMeters, boolean low) throws Exception;

        void odometer(double km) throws Exception;
    }

    private static final Object LOCK = new Object();
    private static Thread sThread;
    private static volatile boolean sRunning;
    private static Out sOut;

    private LiveData() {}

    static void start(Out out) {
        synchronized (LOCK) {
            sOut = out;
            if (sRunning) {
                return;
            }
            sRunning = true;
            sThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "EvLiveData");
            sThread.setDaemon(true);
            sThread.start();
            Log.i(TAG, "started");
        }
    }

    static void stop() {
        Thread t;
        synchronized (LOCK) {
            sRunning = false;
            t = sThread;
            sThread = null;
            sOut = null;
        }
        if (t != null) {
            t.interrupt();
            if (t != Thread.currentThread()) {
                try {
                    t.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Log.i(TAG, "stopped");
        }
    }

    private static void loop() {
        while (true) {
            try {
                EvCar.pollNav();
                int soc = EvCar.hev(HEV_DISPLAY_SOC, MAX_AGE_MS), dte = EvCar.rangeKm(MAX_AGE_MS);
                int odo = EvCar.hev(HEV_ODOMETER, MAX_AGE_MS);
                synchronized (LOCK) {
                    // Sends hold LOCK, so stop() (also from SensorSource.shutdown) waits for
                    // one under way. Only the current worker sends: after a quick reconnect
                    // an old one ends here instead of sending for the new session.
                    if (!sRunning || sThread != Thread.currentThread() || sOut == null) {
                        break;
                    }
                    send(sOut, soc, dte, odo);
                }
            } catch (Throwable t) {
                Log.w(TAG, "send failed: " + t);
            }
            try {
                Thread.sleep(PERIOD_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    /** One round: socHalf the HEV raw (0.5%), dteKm the cluster's range, odoRaw the HEV raw (0.1 km); -1 unknown. */
    static void send(Out out, int socHalf, int dteKm, int odoRaw) throws Exception {
        int[] f = fuel(socHalf, dteKm);
        if (f != null) {
            out.fuel(f[0], f[1], f[2] != 0);
        }
        if (odoRaw > 0) {
            out.odometer(odoRaw / 10.0);
        }
    }

    /** {percent, range m (-1 unknown), low 0/1} for the fuel sensor, or null without a state of charge */
    static int[] fuel(int socHalf, int dteKm) {
        if (socHalf < 0 || socHalf > 200) {
            return null;
        }
        int pct = (socHalf + 1) / 2;   // the cluster rounds the half up
        int range = dteKm >= 0 && dteKm < 1000 ? dteKm * 1000 : -1;
        return new int[] { pct, range, pct <= LOW_PCT ? 1 : 0 };
    }
}
