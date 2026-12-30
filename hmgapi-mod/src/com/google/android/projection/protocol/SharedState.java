package com.google.android.projection.protocol;

import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hands what the mod has learned about the car to the relay service, which keeps a
 * copy every app process of the mod can read (the CarPlay half's process can't read
 * GPM's private files; RelayService.State). GPM's files stay the learners' own copy
 * (EvModelSender's capacity, RoadLearn, ChargeLearn): this only copies them over.
 *
 * And the other way: what the CarPlay half last told the relay (the status Apple Maps got)
 * goes to the EV log, every HEAR_MS. As often, the car is asked for the outside temperature
 * the consumption's cold part needs: nothing else may be asking (turn()).
 *
 * Every PERIOD_MS, on its own thread: the values now (current()), compared with what
 * the relay last accepted; a changed one is sent as "put <key> <value>", a gone one
 * (learning turned off) as "forget <key>". The relay not answering (not up yet) just
 * waits for the next round.
 *
 * Keys and values as RelayService documents them:
 *   capacity_wh   EvModelSender.sharedCapacity() ("<Wh> <1|0>", the Wh Maps gets), once learned
 *   road_scale    RoadLearn's file ("<sum> <n>")
 *   charge_curve  ChargeLearn's file, lines joined by ";"
 *   dc_curve      dcCurve(): the 4.1 curve Maps gets, at the capacity Maps gets
 *   consumption   consumption(): what Apple Maps' consumption figures are adjusted by,
 *                 "1 <level|-> <n> <coldAdd> <tempC|->" ("1": this format)
 * Never throws out of its thread; never blocks GPM's (Relay calls take up to 5 s).
 */
final class SharedState {
    private static final String TAG = "EvModelSender";
    static final long PERIOD_MS = 60000;
    static final long FIRST_MS = 15000;
    static final long HEAR_MS = 10000;
    static final String[] KEYS = {"capacity_wh", "road_scale", "charge_curve", "dc_curve", "consumption"};
    static final int MAX_CHARS = 600;   // RelayService.State.MAX

    private static final Object LOCK = new Object();
    private static Thread sThread;
    /** what the relay last accepted, per key; a key not in it is unknown (sent at the first round) */
    private static final Map<String, String> sSent = new HashMap<String, String>();
    private static final String GONE = "";

    private SharedState() {}

    /** Starts the copying thread once (GPM's process); never throws. */
    static void start() {
        try {
            synchronized (LOCK) {
                if (sThread != null) {
                    return;
                }
                sThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        loop();
                    }
                }, "EvSharedState");
                sThread.setDaemon(true);
                sThread.start();
            }
        } catch (Throwable t) {
            Log.w(TAG, "shared state not started: " + t);
        }
    }

    private static void loop() {
        long next = EvCar.now() + FIRST_MS;
        while (true) {
            try {
                Thread.sleep(Math.max(1, Math.min(HEAR_MS, next - EvCar.now())));
            } catch (InterruptedException e) {
                return;
            }
            next = turn(next, Relay.sTransport);
        }
    }

    /** One turn of the thread, every HEAR_MS at most; a round when it's due (next). Returns when the next one is. */
    static long turn(long next, Relay.Transport relay) {
        if (HmgApiEntry.sCarPlay != null) {   // the CarPlay half runs
            // The logger, the model sender and LiveData ask for the packet the temperature is in
            // too (pollNav shares it), but with the log and learning off and no Android Auto
            // session none of them runs. The answer comes later: for a round after this one.
            if (HmgApiEntry.on("carplay_learned_consumption")) {
                EvCar.pollNav();
            }
            if (HmgApiEntry.evLogOn()) {   // only for the log
                hearCarPlay(relay);
            }
        }
        if (EvCar.now() < next) {
            return next;
        }
        next = EvCar.now() + PERIOD_MS;
        LearnedBackup.sync();   // never throws; first, so a restored value is shared at once
        try {
            sync(current(), relay);
        } catch (Throwable t) {
            Log.w(TAG, "shared state: " + t);
        }
        return next;
    }

    /** The values to share now (null: none, the relay should forget it). Any thread. */
    static Map<String, String> current() {
        Map<String, String> v = new LinkedHashMap<String, String>();
        // capacity_wh and dc_curve from one reading: the CarPlay half takes the curve only
        // when it ends at the shared capacity (ModelContracts.parseCurve)
        String cap = EvModelSender.sharedCapacity();
        v.put("capacity_wh", cap);
        v.put("road_scale", fileValue(RoadLearn.FILE));
        v.put("charge_curve", fileValue(ChargeLearn.FILE));
        v.put("dc_curve", dcCurve(cap != null ? Integer.parseInt(cap.split(" ")[0]) : EvModelSender.capacityWh(),
                ChargeLearn.curveW()));
        v.put("consumption", consumption());
        return v;
    }

    // ---- Apple Maps' consumption (ModelContracts.consumptionFactor) --------------------

    /** the speeds the level is taken at: Apple's last five values, as far as is known (carplay/docs/CONTRACTS.md) */
    static final int[] LEVEL_KPH = {100, 110, 120, 130, 140};
    /** as EvModelSender's: the temperature moves only once the reading is this far from it */
    static final int COLD_HYST_C = 3;
    private static int sColdC = Integer.MIN_VALUE;   // the temperature in use, MIN_VALUE: none read yet

    /** consumption(...) from the car now. A temperature that can't be read keeps the last one. */
    private static String consumption() {
        return consumption(EvModelSender.baseRoadA(), EvModelSender.baseRoadC(), RoadLearn.learned(), RoadLearn.scale(),
                coldC(EvCar.outsideTempC()));
    }

    static synchronized int coldC(float outC) {
        if (!Float.isNaN(outC)) {
            int t = Math.round(outC);
            if (sColdC == Integer.MIN_VALUE || Math.abs(t - sColdC) >= COLD_HYST_C) {
                sColdC = t;
            }
        }
        return sColdC;
    }

    /**
     * "1 <level|-> <n> <coldAdd> <tempC|->". level: what this car uses on the highway, Wh/km
     * (levelWhPerKm at the mean of the n stretches learned), "-" with none. coldAdd: what the
     * cold adds, Wh/km, as Google Maps gets it (the road load's cold penalty times the learned
     * scale). Kept apart, since only the cold may change on the way.
     * learned: RoadLearn.learned(); coldC: MIN_VALUE when no temperature was read yet.
     */
    static String consumption(float a, float c, double[] learned, float scale, int coldC) {
        boolean temp = coldC != Integer.MIN_VALUE;
        double cold = temp ? RoadLearn.coldDeltaA(coldC) * (1 + EvModelTemplate.DL_FRACTION) / 3.6 * scale : 0;
        return "1 " + (learned == null ? "-" : String.valueOf(round1(levelWhPerKm(learned[0] / learned[1], a, c))))
                + " " + (learned == null ? 0 : (int) learned[1]) + " " + round1(cold) + " " + (temp ? String.valueOf(coldC) : "-");
    }

    /**
     * Wh/km from the battery, the mean over LEVEL_KPH: the model Google Maps gets with its road
     * load (A, C) times r, drivetrain loss included. No climate and no cold: Apple Maps gets
     * the climate as its auxiliary power, and the cold apart.
     */
    static double levelWhPerKm(double r, double a, double c) {
        double sum = 0;
        for (int kph : LEVEL_KPH) {
            double v = kph / 3.6;
            sum += (r * (a + c * v * v) * (1 + EvModelTemplate.DL_FRACTION)
                    + EvModelTemplate.DL_SPIN_W / v + EvModelTemplate.DL_SPIN_W_PER_MPS) / 3.6;
        }
        return sum / LEVEL_KPH.length;
    }

    private static double round1(double x) {
        return Math.round(x * 10) / 10.0;
    }

    // ---- what the CarPlay half tells -----------------------------------------------------

    /** "hear carplay" to the EV log (EvDriveLog.setCarPlay). Nothing told, or no relay: the last one there runs out by itself. */
    static void hearCarPlay(Relay.Transport relay) {
        try {
            long now = EvCar.now();
            String a = relay.exchange("hear carplay");
            if (a == null || !a.startsWith("ok ") || "ok -".equals(a.trim())) {
                return;
            }
            String[] w = a.trim().split(" ");
            if (w.length != 2 + EvDriveLog.CARPLAY_VALUES) {
                return;
            }
            float[] v = new float[EvDriveLog.CARPLAY_VALUES];
            for (int i = 0; i < v.length; i++) {
                v[i] = Float.parseFloat(w[i + 2]);
            }
            EvDriveLog.setCarPlay(v, now - Long.parseLong(w[1]) * 1000);
        } catch (Exception e) {
            // no relay now, or not its answer: asked again in HEAR_MS
        }
    }

    /**
     * The 4.1 block as EvModelSender sends it (scaleTemplate): each CURVE_WH point scaled to
     * capWh, rounded as there; the learned powers (curveW, null: the model's). "<Wh>:<W> ...".
     */
    static String dcCurve(int capWh, float[] curveW) {
        int[] e = EvModelTemplate.CURVE_WH;
        long ref = EvModelTemplate.CAPACITY_WH;
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < e.length; i++) {
            long wh = (e[i] * (long) capWh + ref / 2) / ref;
            long w = curveW == null ? EvModelTemplate.CURVE_W[i] : Math.round(curveW[i]);
            if (i > 0) {
                s.append(' ');
            }
            s.append(wh).append(':').append(w);
        }
        return s.toString();
    }

    /** A learner's file in GPM's files dir as one line (its lines joined by ";"), or null. */
    static String fileValue(String name) {
        java.io.File f = EvModelSender.appFile(name);
        if (f == null || !f.isFile()) {
            return null;
        }
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            try {
                StringBuilder s = new StringBuilder();
                String l;
                while ((l = r.readLine()) != null) {
                    l = l.trim();
                    if (l.isEmpty()) {
                        continue;
                    }
                    if (s.length() > 0) {
                        s.append(';');
                    }
                    s.append(l);
                }
                return shareable(s.toString()) ? s.toString() : null;
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** what the relay takes: numbers, spaces, ':' and ';' (RelayService.State.valid) */
    static boolean shareable(String v) {
        return v != null && !v.trim().isEmpty() && v.length() <= MAX_CHARS && v.matches("[0-9eE.:;+\\- ]+");
    }

    /** The requests that bring the relay to now, given what it last accepted (sent). */
    static List<String> requests(Map<String, String> now, Map<String, String> sent) {
        List<String> out = new ArrayList<String>();
        for (String k : KEYS) {
            String v = now.get(k);
            String was = sent.get(k);
            if (v == null) {
                if (!GONE.equals(was)) {
                    out.add("forget " + k);
                }
            } else if (!v.equals(was)) {
                out.add("put " + k + " " + v);
            }
        }
        return out;
    }

    /**
     * One round: sends what changed. The relay not answering ends the round (it isn't up);
     * a key it refuses is logged and asked again next round, and the rest still go.
     */
    static int sync(Map<String, String> now, Relay.Transport relay) {
        synchronized (sSent) {
            int n = 0;
            for (String r : requests(now, sSent)) {
                String answer;
                try {
                    answer = relay.exchange(r);
                } catch (Exception e) {
                    return n;
                }
                if (answer == null) {
                    return n;
                }
                if (!answer.startsWith("ok")) {
                    Log.w(TAG, "shared state: " + r.split(" ")[0] + " " + r.split(" ")[1] + ": " + answer);
                    continue;
                }
                String[] w = r.split(" ", 3);
                sSent.put(w[1], "forget".equals(w[0]) ? GONE : w[2]);
                n++;
            }
            return n;
        }
    }

    /** test hook */
    static void resetForTest() {
        synchronized (sSent) {
            sSent.clear();
        }
        synchronized (SharedState.class) {
            sColdC = Integer.MIN_VALUE;
        }
    }
}
