package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
/**
 * Apple's contracts from the Android Auto half's energy model (projection-ev-routing #42,
 * "one model, two outputs"). Plain Java, no org.json: the combined mod's host tests check
 * it against the Android Auto half's own classes.
 *
 * Charging: vehicle_energy_axis_wh / vehicle_charge_axis_w are the DC charge curve Google
 * Maps gets (block 4.1), which the Android Auto half hands the relay service as dc_curve:
 * 11 points, energy at this car's learned usable capacity, charger-side power, learned
 * where it has learned this car's DC stops. Both sides plan with one curve.
 * energy_w_per_h and efficiency_factor keep today's treatment: what energy_w_per_h means is
 * unresolved (docs/CONTRACTS.md), so it is the profile's reference sequence scaled by
 * capacity / reference, as the bundled capacity variants were made; efficiency_factor is
 * the profile's.
 *
 * Altitude: from the model's mass and drivetrain loss instead of the copied 6.42 / 4.33.
 * Climbing one metre takes m g h at the wheels, and the drivetrain's proportional loss on
 * top (the model's loss map: spin loss plus DRIVE_LOSS of wheel power; spin is time-based
 * and Apple's auxiliary power covers time); descending gives m g h back through regen,
 * less the same fraction.
 *
 * Consumption: the 10 vehicle_consumption_values_wh_per_m stay the profile's, all moved
 * together (consumptionValues): times a factor for what this car has been measured to use on
 * the highway, plus what the cold adds. They seem to be values by speed, the last five 100 to
 * 140 km/h (docs/CONTRACTS.md: another project's finding, not confirmed by us), so the car's
 * level at those speeds is compared with theirs. The learned road scale itself would be wrong
 * here: it is relative to the Android Auto half's model, not to these values.
 */
public final class ModelContracts {
    private ModelContracts() {}

    public static final int CHARGING_MODEL_ID = 12582922;
    /** the Android Auto half's model (tools/build_ioniq5_model.py MASS_KG, EvModelTemplate.DL_FRACTION) */
    public static final double MASS_KG = 2200;
    public static final double DRIVE_LOSS = 0.06;
    static final double G = 9.80665;
    public static final int POINTS = 11;
    public static final int W_PER_H_POINTS = 21;

    /** Wh from the battery per metre climbed */
    public static double altitudeGainWhPerM(double massKg, double driveLoss) {
        return round2(massKg * G / 3600.0 * (1 + driveLoss));
    }

    /** Wh back into the battery per metre descended (positive, as the profiles have it) */
    public static double altitudeLossWhPerM(double massKg, double driveLoss) {
        return round2(massKg * G / 3600.0 * (1 - driveLoss));
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** dc_curve "<Wh>:<W> ..." as {energies, powers}; IllegalArgumentException if it isn't one */
    public static long[][] parseCurve(String dcCurve, int capacityWh) {
        if (dcCurve == null) {
            throw new IllegalArgumentException("no DC curve");
        }
        String[] p = dcCurve.trim().split(" ");
        if (p.length != POINTS) {
            throw new IllegalArgumentException("DC curve: " + p.length + " points, not " + POINTS);
        }
        long[] e = new long[POINTS], w = new long[POINTS];
        for (int i = 0; i < POINTS; i++) {
            String[] x = p[i].split(":");
            if (x.length != 2) {
                throw new IllegalArgumentException("DC curve point " + p[i]);
            }
            e[i] = Long.parseLong(x[0]);
            w[i] = Long.parseLong(x[1]);
            if (w[i] < 1000 || w[i] > 1000000 || (i == 0 ? e[i] != 0 : e[i] < e[i - 1])) {
                throw new IllegalArgumentException("DC curve point " + p[i]);
            }
        }
        if (Math.abs(e[POINTS - 1] - capacityWh) > 1) {
            throw new IllegalArgumentException("DC curve ends at " + e[POINTS - 1] + " Wh, the capacity is " + capacityWh + " Wh");
        }
        return new long[][] {e, w};
    }

    /** a learned capacity ("<Wh> <1|0>", the relay's capacity_wh) in Wh, or 0 if there's none usable */
    public static int capacity(String value) {
        if (value == null) {
            return 0;
        }
        try {
            int wh = Integer.parseInt(value.trim().split(" ")[0]);
            return wh >= 30000 && wh <= 120000 ? wh : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static final int CONSUMPTION_POINTS = 10;
    /** how many highway stretches the profile's values count as, as RoadLearn's prior */
    static final double PRIOR = 20;
    /** down 10% at most, up 30%: an error should leave more charge on arrival, not less */
    static final double FACTOR_MIN = 0.90, FACTOR_MAX = 1.30;
    /** the most the cold can add, Wh/km: the model's penalty at its coldest times the highest learned scale is 260 */
    static final double COLD_MAX = 270;
    /** what a value may be, Wh/m; outside, the whole adjustment is refused */
    static final double VALUE_MIN = 0.03, VALUE_MAX = 0.9;

    /**
     * What the consumption values are multiplied by: level is what this car uses at 100 to 140
     * km/h, Wh/km without climate and cold, the mean of n highway stretches; bundled the
     * profile's ten values. 1 with n = 0; the more stretches, the closer to level / theirs.
     */
    public static double consumptionFactor(double level, int n, double[] bundled) {
        if (n <= 0) {
            return 1;
        }
        double theirs = 0;
        for (int i = CONSUMPTION_POINTS / 2; i < CONSUMPTION_POINTS; i++) {
            theirs += bundled[i] * 1000 / (CONSUMPTION_POINTS / 2);
        }
        return Math.max(FACTOR_MIN, Math.min(FACTOR_MAX, (PRIOR + n * level / theirs) / (PRIOR + n)));
    }

    /** the ten values times factor, plus coldWhPerKm; IllegalArgumentException if a result can't be right */
    public static double[] consumptionValues(double[] bundled, double factor, double coldWhPerKm) {
        double[] v = new double[bundled.length];
        for (int i = 0; i < v.length; i++) {
            v[i] = Math.round((bundled[i] * factor + coldWhPerKm / 1000) * 100000) / 100000.0;
            if (!(v[i] >= VALUE_MIN && v[i] <= VALUE_MAX)) {
                throw new IllegalArgumentException("consumption value " + (i + 1) + " would be " + v[i] + " Wh/m");
            }
        }
        return v;
    }

    /**
     * The relay's consumption, "1 <level|-> <n> <coldAdd> <tempC|->" (SharedState.consumption),
     * as {level, n, coldAdd, tempC}, "-" as NaN; IllegalArgumentException if it isn't one.
     */
    public static double[] parseConsumption(String value) {
        String[] p = value == null ? new String[0] : value.trim().split(" ");
        if (p.length != 5 || !"1".equals(p[0])) {
            throw new IllegalArgumentException("consumption \"" + value + "\"");
        }
        double level = "-".equals(p[1]) ? Double.NaN : Double.parseDouble(p[1]);
        int n = Integer.parseInt(p[2]);
        double cold = Double.parseDouble(p[3]);
        double temp = "-".equals(p[4]) ? Double.NaN : Double.parseDouble(p[4]);
        if (n < 0 || n > 0 && !(level > 0 && level < 10000)) {
            throw new IllegalArgumentException("consumption level " + p[1] + " from " + p[2]);
        }
        if (!(cold >= 0 && cold <= COLD_MAX)) {
            throw new IllegalArgumentException("consumption cold " + p[3] + " Wh/km");
        }
        return new double[] {level, n, cold, temp};
    }

    /**
     * The charging contract (compact JSON, as VehicleSource sends it) for this capacity and
     * DC curve. wPerHReference: the profile's 21 energy_w_per_h at referenceWh.
     */
    public static String charging(int capacityWh, String dcCurve, double[] wPerHReference, int referenceWh, double efficiency) {
        long[][] c = parseCurve(dcCurve, capacityWh);
        if (wPerHReference.length != W_PER_H_POINTS || referenceWh <= 0) {
            throw new IllegalArgumentException("energy_w_per_h reference");
        }
        StringBuilder s = new StringBuilder();
        s.append("{\"model_id\":").append(CHARGING_MODEL_ID).append(",\"vehicle_parameters\":{");
        s.append("\"vehicle_energy_axis_wh\":");
        list(s, c[0]);
        s.append(",\"vehicle_charge_axis_w\":");
        list(s, c[1]);
        long[] wph = new long[W_PER_H_POINTS];
        for (int i = 0; i < W_PER_H_POINTS; i++) {
            wph[i] = Math.round(wPerHReference[i] * capacityWh / referenceWh);
        }
        s.append(",\"energy_w_per_h\":");
        list(s, wph);
        s.append(",\"efficiency_factor\":").append(efficiency).append("}}");
        return s.toString();
    }

    private static void list(StringBuilder s, long[] v) {
        s.append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                s.append(',');
            }
            s.append(v[i]);
        }
        s.append(']');
    }

    /** Wh of usable energy from the BMS available energy (HEV 0x31, 2 Wh steps), or -1 if invalid */
    public static int availableWh(int raw, int capacityWh) {
        if (raw <= 0 || raw >= 0xffff) {
            return -1;
        }
        int wh = raw * 2;
        return wh > capacityWh + 2000 ? -1 : Math.min(wh, capacityWh);
    }
}
