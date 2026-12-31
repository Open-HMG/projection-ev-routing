package com.google.android.projection.protocol;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * RoadLearn: the on-car road load scale, on synthetic drives (always) and on
 * real EV logs (EV_LOGS=<folder of egmp-*.csv>: replays them in name order,
 * the way EvDriveLog feeds the head unit's rows, and prints the scale).
 */
public class RoadLearnTest {
    static int passed, failed;

    static void check(boolean ok, String what) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL " + what);
        }
    }

    static final float A = 196f, C = 0.493f;

    /** Battery Wh for one 5 s row at kph, for a car whose real road load is trueScale x the model's. */
    static double rowWh(float kph, float trueScale, int hvacRaw, double dt) {
        double v = kph / 3.6;
        double wheel = (A * v + C * v * v * v) * (1 + EvModelTemplate.DL_FRACTION);
        double spin = EvModelTemplate.DL_SPIN_W + EvModelTemplate.DL_SPIN_W_PER_MPS * v;
        return (trueScale * wheel + spin + hvacRaw * RoadLearn.HVAC_W_PER_UNIT) * dt / 3600;
    }

    /** Drive km at kph; returns the row time after it. */
    static long drive(long t, double[] state, float km, float kph, float trueScale, int hvacRaw,
            boolean chargingHalfway) {
        return drive(t, state, km, kph, trueScale, hvacRaw, chargingHalfway, hvacRaw);
    }

    /** As drive(), the log's climate column (0x4f) reading hvacLogged */
    static long drive(long t, double[] state, float km, float kph, float trueScale, int hvacRaw,
            boolean chargingHalfway, int hvacLogged) {
        return driveW(t, state, km, kph, trueScale, hvacRaw, chargingHalfway,
                RoadLearn.climateW(false, hvacLogged, -1, -1));
    }

    /** As drive(), with the climate EvDriveLog hands RoadLearn (W, NaN unknown) */
    static long driveW(long t, double[] state, float km, float kph, float trueScale, int hvacRaw,
            boolean chargingHalfway, float climateLogged) {
        double dt = 5;
        double stepKm = kph / 3.6 * dt / 1000;
        int rows = (int) Math.ceil(km / stepKm);
        for (int i = 0; i < rows; i++) {
            t += (long) dt;
            state[0] -= rowWh(kph, trueScale, hvacRaw, dt);   // energy Wh
            state[1] += stepKm;                               // odometer km
            boolean chg = chargingHalfway && i == rows / 2;
            RoadLearn.row(t, (int) Math.round(state[0]), (float) state[1], kph, 20f, climateLogged, chg, A, C);
        }
        return t;
    }

    public static void main(String[] args) throws Exception {
        // steady highway, a car using 85% of the model's road load
        RoadLearn.resetForTest();
        double[] s = {60000, 0};
        long t = drive(0, s, 102f, 110f, 0.85f, 25, false);   // stretches overshoot 10 km by up to a row
        int n = RoadLearn.samples();
        check(n == 10, "102 km in 10 km stretches: 10 samples, got " + n);
        float want = (RoadLearn.PRIOR + 10 * 0.85f) / (RoadLearn.PRIOR + 10);
        check(Math.abs(RoadLearn.scale() - want) < 0.01f, "scale " + RoadLearn.scale() + " ~ " + want);

        // the samples as they are, for the CarPlay half (SharedState.consumption)
        double[] raw = RoadLearn.learned();
        check(raw != null && raw[1] == 10 && Math.abs(raw[0] / raw[1] - 0.85) < 0.01, "learned(): 0.85 without the prior");
        RoadLearn.resetForTest();
        check(RoadLearn.learned() == null, "learned(): null when nothing is");

        // climate power is measured and taken out: same car with the heater on
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        drive(0, s, 102f, 110f, 0.85f, 150, false);
        check(Math.abs(RoadLearn.scale() - want) < 0.01f, "3 kW of climate doesn't move it: " + RoadLearn.scale());

        // climate power not sent (0xffff, the Creta): none, not 65535 x 20 W
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        drive(0, s, 102f, 110f, 0.85f, 0, false, RoadLearn.INVALID16);
        check(Math.abs(RoadLearn.scale() - want) < 0.01f, "climate not sent (0xffff) counts as none: " + RoadLearn.scale());

        // below CAN database generation 2 (the Creta) no 0x4f: the consumption screen's climate
        // (0x2a, 10 W steps) is taken out instead. 960 W is the Creta's compressor at LO with
        // fan 9 (raw 96, the screen's Climate 0.96 kW).
        CanDb.set(1);
        boolean screen = CanDb.older();
        check(screen, "generation 1 reads the consumption screen");
        CanDb.set(2);
        check(!CanDb.older(), "generation 2 (E-GMP) doesn't");
        CanDb.set(CanDb.UNKNOWN);
        check(!CanDb.older(), "nor does a generation not known");
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        driveW(0, s, 102f, 110f, 0.85f, 48, false, RoadLearn.climateW(screen, RoadLearn.INVALID16, 96, 0));
        check(Math.abs(RoadLearn.scale() - want) < 0.01f, "Creta: 960 W of A/C (0x2a 96) doesn't move it: " + RoadLearn.scale());
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        driveW(0, s, 102f, 110f, 0.85f, 48, false, RoadLearn.climateW(screen, RoadLearn.INVALID16, RoadLearn.INVALID16, 0));
        float unseen = RoadLearn.scale();
        check(unseen > want + 0.01f, "Creta, compressor not read: the A/C is learned as road load: " + unseen + " > " + want);
        RoadLearn.resetForTest();

        // which climate each car gives RoadLearn
        check(RoadLearn.climateW(false, 25, -1, -1) == 500f, "E-GMP: 0x4f 25 = 500 W");
        check(Float.isNaN(RoadLearn.climateW(false, RoadLearn.INVALID16, 96, 0)), "E-GMP: 0x4f not sent = unknown, 0x2a not used");
        check(Float.isNaN(RoadLearn.climateW(false, -1, -1, -1)), "E-GMP: 0x4f unread = unknown");
        check(RoadLearn.climateW(true, RoadLearn.INVALID16, 96, 0) == 960f, "screen: 0x2a 96 = 960 W");
        check(RoadLearn.climateW(true, RoadLearn.INVALID16, 96, 6) == 720f, "screen: 4 units per 0x33 unit are the battery's cooling: 720 W");
        check(RoadLearn.climateW(true, RoadLearn.INVALID16, 96, RoadLearn.INVALID8) == 960f, "screen: 0x33 not sent, nothing taken off");
        check(RoadLearn.climateW(true, RoadLearn.INVALID16, 96, -1) == 960f, "screen: 0x33 unread, nothing taken off");
        check(RoadLearn.climateW(true, RoadLearn.INVALID16, 2, 6) == 0f, "screen: never below 0");
        check(Float.isNaN(RoadLearn.climateW(true, 25, -1, 0)), "screen: 0x2a unread = unknown, 0x4f not used");
        check(Float.isNaN(RoadLearn.climateW(true, 25, RoadLearn.INVALID16, 0)), "screen: 0x2a not sent = unknown");

        // city speeds teach nothing
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        drive(0, s, 50f, 40f, 0.85f, 25, false);
        check(RoadLearn.samples() == 0, "40 km/h: no samples, got " + RoadLearn.samples());
        check(RoadLearn.scale() == 1f, "nothing learned: scale 1");

        // charging or a gap restarts the stretch
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        drive(0, s, 15f, 110f, 0.85f, 25, true);   // charging row at 7.5 km
        check(RoadLearn.samples() == 0, "a charging row cuts the stretch: " + RoadLearn.samples());
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        t = drive(0, s, 8f, 110f, 0.85f, 25, false);
        drive(t + 120, s, 8f, 110f, 0.85f, 25, false);   // the unit slept 2 min
        check(RoadLearn.samples() == 0, "a 2 min gap cuts the stretch: " + RoadLearn.samples());

        // clamped: a car at half the model stops at SCALE_MIN
        RoadLearn.resetForTest();
        s = new double[] {80000, 0};
        drive(0, s, 1000.5f, 110f, 0.5f, 25, false);
        check(RoadLearn.scale() == RoadLearn.SCALE_MIN, "clamped at " + RoadLearn.SCALE_MIN + ": " + RoadLearn.scale());

        // a nonsense stretch (energy jumped) is not a sample
        RoadLearn.resetForTest();
        s = new double[] {60000, 0};
        t = drive(0, s, 5f, 110f, 1f, 25, false);
        s[0] -= 8000;   // BMS recalibration: 8 kWh gone in one row
        drive(t, s, 6f, 110f, 1f, 25, false);
        check(RoadLearn.samples() == 0, "an 8 kWh jump isn't a sample: " + RoadLearn.samples());

        // off: scale 1, nothing learned
        RoadLearn.resetForTest();
        RoadLearn.setEnabled(false);
        s = new double[] {60000, 0};
        drive(0, s, 50.5f, 110f, 0.85f, 25, false);
        check(RoadLearn.scale() == 1f && RoadLearn.samples() == 0, "off: scale 1, no samples");
        RoadLearn.setEnabled(true);

        // another EV: the shipped model counts for fewer stretches, so it learns faster
        RoadLearn.resetForTest();
        RoadLearn.setPrior(RoadLearn.PRIOR_OTHER);
        s = new double[] {60000, 0};
        drive(0, s, 102f, 110f, 0.85f, 25, false);
        float other = (RoadLearn.PRIOR_OTHER + 10 * 0.85f) / (RoadLearn.PRIOR_OTHER + 10);
        check(Math.abs(RoadLearn.scale() - other) < 0.01f && other < want - 0.04f,
                "not E-GMP: " + RoadLearn.scale() + " ~ " + other + " after 100 km (E-GMP " + want + ")");
        RoadLearn.resetForTest();

        // the same cold penalty as the sender's
        check(RoadLearn.coldDeltaA(15f) == 0f && Math.abs(RoadLearn.coldDeltaA(-6.7f) - 156f) < 0.01f
                && RoadLearn.coldDeltaA(-50f) == 679f, "cold penalty matches COLD_DELTA_A");

        String dir = System.getenv("EV_LOGS");
        if (dir != null && !dir.isEmpty()) {
            replay(new File(dir));
        }
        System.out.println("RoadLearnTest: " + passed + " passed, " + failed + " failed");
        System.exit(failed > 0 ? 1 : 0);
    }

    /** Replays a folder of logs through RoadLearn in name order (EV_LOGS). */
    static void replay(File dir) throws Exception {
        RoadLearn.resetForTest();
        File[] files = dir.listFiles();
        Arrays.sort(files);
        long base = 0;
        for (File f : files) {
            if (!f.getName().endsWith(".csv")) {
                continue;
            }
            String product = "";
            List<String[]> rows = new ArrayList<String[]>();
            Map<String, Integer> col = new HashMap<String, Integer>();
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("# product=")) {
                        product = line.substring(10);
                    } else if (line.startsWith("#") || line.isEmpty()) {
                        continue;
                    } else if (col.isEmpty()) {
                        String[] h = line.split(",", -1);
                        for (int i = 0; i < h.length; i++) {
                            col.put(h[i], i);
                        }
                    } else {
                        rows.add(line.split(",", -1));
                    }
                }
            } finally {
                r.close();
            }
            boolean screen = screenLog(rows, col);
            int ci = EvModelSender.carIndex(product);
            float a = ci < 0 ? EvModelTemplate.ROAD_A_N : EvModelTemplate.CAR_ROAD_A_N[ci];
            float c = ci < 0 ? EvModelTemplate.ROAD_C_N : EvModelTemplate.CAR_ROAD_C_N[ci];
            long last = base;
            for (String[] v : rows) {
                long t = base + (long) num(v, col, "t_s", 0);
                last = t;
                boolean chg = num(v, col, "chg_sts_raw", 0) >= 1 || num(v, col, "fast_charging_raw", 0) >= 1;
                RoadLearn.row(t, (int) num(v, col, "energy_wh", -1), num(v, col, "odo_delta_km", Float.NaN),
                        num(v, col, "speed_avg_kph", Float.NaN), num(v, col, "out_temp_c", Float.NaN),
                        RoadLearn.climateW(screen, (int) num(v, col, "hvac_raw", -1),
                                (int) num(v, col, "pwr_compressor_raw", -1), (int) num(v, col, "batt_comp_pwr_raw", -1)),
                        chg, a, c);
            }
            base = last + 3600;   // files are separate drives
            System.out.println("  " + f.getName() + ": scale " + RoadLearn.scale() + " after "
                    + RoadLearn.samples() + " stretches");
        }
    }

    /**
     * Whether a log's car reads the consumption screen's climate (CanDb.older): its can_db_gen
     * column, or in a log from before that column, a compressor column with 0x4f never sent.
     */
    static boolean screenLog(List<String[]> rows, Map<String, Integer> col) {
        if (col.containsKey("can_db_gen")) {
            for (String[] v : rows) {
                float g = num(v, col, "can_db_gen", -1);
                if (g >= 0) {
                    return g < CanDb.EGMP;
                }
            }
            return false;
        }
        if (!col.containsKey("pwr_compressor_raw")) {
            return false;
        }
        for (String[] v : rows) {
            float h = num(v, col, "hvac_raw", -1);
            if (h >= 0 && h < RoadLearn.INVALID16) {
                return false;
            }
        }
        return !rows.isEmpty();
    }

    static float num(String[] v, Map<String, Integer> col, String name, float unknown) {
        Integer i = col.get(name);
        if (i == null || i >= v.length || v[i].isEmpty()) {
            return unknown;
        }
        try {
            float x = Float.parseFloat(v[i]);
            return name.equals("out_temp_c") && x <= -40f ? Float.NaN : x;
        } catch (NumberFormatException e) {
            return unknown;
        }
    }
}
