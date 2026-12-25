package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * Host test for EvModelSender.scaleTemplate: the charge curve (4.1) and
 * charge-time tables (8.1) follow the learned usable capacity, so the taper
 * stays at the same SOC. Re-parses the scaled protobuf with a tiny reader
 * (every nested length must add up) and checks the values.
 *
 * Regression (2026-10-29): Maps showed 28 -> 100% in 16 min on a 180 kW
 * charger. Two causes: the tables were on the 77.4 kWh axis with 62.9 kWh in
 * 1.4, and 8.1 was emitted as (energy, seconds from empty) while the server
 * reads (headroom to full, seconds to full), so our fast low-SOC bulk became
 * the last stretch to 100%. Times here are read the server's way (toFull).
 */
public final class ScaleTest {
    static final int REF = EvModelTemplate.CAPACITY_WH;
    static int passed;
    static int failed;

    static void check(boolean ok, String what) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + what);
        }
    }

    // ---- minimal protobuf reader ------------------------------------------

    static final class F {
        int num;
        int wire;
        long v;      // varint value
        int off;     // value offset (length-delimited: payload start)
        int len;     // payload length
    }

    static long[] varint(byte[] b, int off) {  // {value, next offset}
        long v = 0;
        int shift = 0;
        while (true) {
            int x = b[off++] & 0xff;
            v |= (long) (x & 0x7f) << shift;
            if ((x & 0x80) == 0) {
                return new long[] {v, off};
            }
            shift += 7;
            if (shift > 63) {
                throw new IllegalStateException("varint too long");
            }
        }
    }

    static List<F> parse(byte[] b, int start, int end) {
        List<F> out = new ArrayList<F>();
        int off = start;
        while (off < end) {
            long[] t = varint(b, off);
            off = (int) t[1];
            F f = new F();
            f.num = (int) (t[0] >>> 3);
            f.wire = (int) (t[0] & 7);
            if (f.wire == 0) {
                long[] v = varint(b, off);
                f.v = v[0];
                f.off = off;
                off = (int) v[1];
            } else if (f.wire == 2) {
                long[] l = varint(b, off);
                f.off = (int) l[1];
                f.len = (int) l[0];
                off = f.off + f.len;
            } else if (f.wire == 5) {
                f.off = off;
                off += 4;
            } else if (f.wire == 1) {
                f.off = off;
                off += 8;
            } else {
                throw new IllegalStateException("wire type " + f.wire);
            }
            out.add(f);
        }
        if (off != end) {
            throw new IllegalStateException("message overruns its length");
        }
        return out;
    }

    static List<F> sub(byte[] b, F f) {
        return parse(b, f.off, f.off + f.len);
    }

    static F one(List<F> fs, int num) {
        F r = null;
        for (F f : fs) {
            if (f.num == num) {
                r = f;
            }
        }
        return r;
    }

    /** The VehicleEnergyModel inside [80 03][BA 01 len][model]. */
    static List<F> model(byte[] msg) {
        if ((msg[0] & 0xff) != 0x80 || msg[1] != 3) {
            throw new IllegalStateException("not a SensorBatch message");
        }
        List<F> batch = parse(msg, 2, msg.length);
        if (batch.size() != 1 || batch.get(0).num != 23) {
            throw new IllegalStateException("expected one field 23");
        }
        return sub(msg, batch.get(0));
    }

    /** 4.1 as {energy_wh, power_w} pairs. */
    static List<long[]> curve(byte[] msg) {
        List<long[]> out = new ArrayList<long[]>();
        for (F p : sub(msg, one(model(msg), 4))) {
            if (p.num == 1) {
                List<F> ep = sub(msg, p);
                out.add(new long[] {one(ep, 1).v, one(ep, 2).v});
            }
        }
        return out;
    }

    /** 8.1 rows: charger W -> list of {energy_wh, seconds}. */
    static List<Object[]> tables(byte[] msg) {
        List<Object[]> out = new ArrayList<Object[]>();
        for (F row : sub(msg, one(model(msg), 8))) {
            if (row.num != 1) {
                continue;
            }
            long charger = -1;
            List<long[]> pts = new ArrayList<long[]>();
            for (F f : sub(msg, row)) {
                if (f.num == 1) {
                    charger = f.v;
                } else if (f.num == 2) {
                    List<F> et = sub(msg, f);
                    pts.add(new long[] {one(et, 1).v, one(et, 2).v});
                }
            }
            out.add(new Object[] {Long.valueOf(charger), pts});
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<long[]> row(byte[] msg, long charger) {
        for (Object[] r : tables(msg)) {
            if (((Long) r[0]).longValue() == charger) {
                return (List<long[]>) r[1];
            }
        }
        throw new IllegalStateException("no row " + charger);
    }

    /**
     * Seconds to full with h Wh of headroom left. 8.1 points are (headroom
     * to full, seconds to full) in descending headroom, like Ford's DC rows;
     * (0, 0) is implicit (zero varints aren't encoded).
     */
    static double toFull(List<long[]> pts, double h) {
        long[] b = new long[] {0, 0};
        for (int i = pts.size() - 1; i >= 0; i--) {
            long[] a = pts.get(i);
            if (h <= a[0]) {
                return b[1] + (a[1] - b[1]) * (h - b[0]) / (double) (a[0] - b[0]);
            }
            b = a;
        }
        return pts.get(0)[1];
    }

    /** Minutes from fromPct to toPct of capWh on this row, the way the
     *  server reads it: T(headroom at from) - T(headroom at to). */
    static double minutes(byte[] msg, long charger, int capWh, double fromPct, double toPct) {
        List<long[]> pts = row(msg, charger);
        return (toFull(pts, capWh * (100 - fromPct) / 100)
                - toFull(pts, capWh * (100 - toPct) / 100)) / 60;
    }

    // ---- the checks -------------------------------------------------------------

    static void checkScaled(byte[] tmpl, byte[] msg, int capWh) {
        String c = " (cap " + capWh + ")";
        check(msg.length == tmpl.length, "same length" + c);
        List<long[]> c0 = curve(tmpl);
        List<long[]> c1 = curve(msg);
        check(c0.size() == c1.size() && c1.size() >= 5, "4.1 point count" + c);
        boolean powers = true;
        boolean shape = true;
        boolean le = true;
        for (int i = 0; i < c1.size(); i++) {
            powers &= c0.get(i)[1] == c1.get(i)[1];
            double soc0 = c0.get(i)[0] / (double) REF;
            double soc1 = c1.get(i)[0] / (double) capWh;
            shape &= Math.abs(soc0 - soc1) < 1e-4;
            le &= c1.get(i)[0] <= capWh;
        }
        check(powers, "4.1 powers unchanged" + c);
        check(shape, "4.1 keeps its SOC shape" + c);
        check(le, "4.1 energy <= capacity" + c);
        check(c1.get(c1.size() - 1)[0] == capWh, "4.1 ends at capacity" + c);

        List<Object[]> t0 = tables(tmpl);
        List<Object[]> t1 = tables(msg);
        check(t0.size() == t1.size() && t1.size() == 16, "8.1 row count" + c);
        double k = capWh / (double) REF;
        for (int r = 0; r < t1.size(); r++) {
            long charger = ((Long) t1.get(r)[0]).longValue();
            String rc = " row " + charger + c;
            check(charger == ((Long) t0.get(r)[0]).longValue(), "charger power unchanged" + rc);
            @SuppressWarnings("unchecked")
            List<long[]> p0 = (List<long[]>) t0.get(r)[1];
            @SuppressWarnings("unchecked")
            List<long[]> p1 = (List<long[]>) t1.get(r)[1];
            check(p0.size() == p1.size(), "point count" + rc);
            boolean ok = true;
            boolean mono = true;
            boolean timeK = true;
            for (int i = 0; i < p1.size(); i++) {
                ok &= p1.get(i)[0] <= capWh;
                if (i > 0) {  // descending headroom, descending time to full
                    mono &= p1.get(i)[0] < p1.get(i - 1)[0] && p1.get(i)[1] < p1.get(i - 1)[1];
                }
                // every seconds value scales by k (rounding only)
                double want = p0.get(i)[1] * k;
                double got = p1.get(i)[1];
                timeK &= Math.abs(got - want) <= 1;
            }
            check(ok, "8.1 headroom <= capacity" + rc);
            check(mono, "8.1 monotonic decreasing" + rc);
            check(timeK, "8.1 seconds ~ k x reference" + rc);
            check(Math.abs(p1.get(0)[0] - capWh) <= 1, "8.1 first headroom = capacity" + rc);
            long last = p1.get(p1.size() - 1)[0];
            check(last > 0 && last <= capWh / 100, "8.1 last headroom > 0 and <= 1%" + rc);
        }
    }

    /**
     * VEM v1.2 fields in block 1: mass 1.2 (kg), hvac_status 1.5 (live, one byte), battery
     * temperature 1.8 (live float), max charging rate 1.10; and hvacStep's hysteresis.
     */
    static void checkVemV12(byte[] tmpl) {
        check(tmpl[EvModelTemplate.HVAC_OFFSET - 1] == (5 << 3) && tmpl[EvModelTemplate.HVAC_OFFSET] == 0,
                "1.5 hvac_status placeholder 0 at HVAC_OFFSET");
        check(tmpl[EvModelTemplate.BATT_TEMP_OFFSET - 1] == (8 << 3 | 5), "1.8 battery_temp_c is a float at BATT_TEMP_OFFSET");
        int bits = (tmpl[EvModelTemplate.BATT_TEMP_OFFSET] & 0xff) | (tmpl[EvModelTemplate.BATT_TEMP_OFFSET + 1] & 0xff) << 8
                | (tmpl[EvModelTemplate.BATT_TEMP_OFFSET + 2] & 0xff) << 16 | (tmpl[EvModelTemplate.BATT_TEMP_OFFSET + 3] & 0xff) << 24;
        check(Float.intBitsToFloat(bits) == EvModelTemplate.BATT_TEMP_PLACEHOLDER_C, "1.8 placeholder value");
        // mass 2200 kg: 1.2 = {1: 2200} right after the battery header (batch 80 03, tag BA 01, len, tag 0A, len)
        boolean mass = false;
        for (int i = 0; i + 4 < 40; i++) {
            if (tmpl[i] == 0x12 && tmpl[i + 1] == 3 && tmpl[i + 2] == 0x08
                    && ((tmpl[i + 3] & 0x7f) | (tmpl[i + 4] & 0x7f) << 7) == 2200) {
                mass = true;
            }
        }
        check(mass, "1.2 mass_kg = 2200");
        // max charging rate 1.10 = 235000: tag 0x50, varint
        boolean rate = false;
        for (int i = 0; i + 3 < 80; i++) {
            if (tmpl[i] == 0x50 && ((tmpl[i + 1] & 0x7f) | (tmpl[i + 2] & 0x7f) << 7 | (tmpl[i + 3] & 0x7f) << 14) == 235000) {
                rate = true;
            }
        }
        check(rate, "1.10 max_charging_rate_w = 235000");

        EvModelSender.resetHvac();
        int on = (int) Math.ceil(EvModelSender.HVAC_ON_W / EvModelSender.CLIMATE_W_PER_UNIT);
        check(EvModelSender.hvacStep(-1, 0) == EvModelSender.HVAC_UNKNOWN, "hvac: unknown before any reading");
        check(EvModelSender.hvacStep(on, 1000) == EvModelSender.HVAC_ON, "hvac: first reading sent at once");
        check(EvModelSender.hvacStep(0, 2000) == EvModelSender.HVAC_ON, "hvac: off not sent before the hold");
        check(EvModelSender.hvacStep(-1, 30000) == EvModelSender.HVAC_ON, "hvac: unknown keeps the last state");
        check(EvModelSender.hvacStep(0, 40000) == EvModelSender.HVAC_ON, "hvac: off again restarts the hold");
        check(EvModelSender.hvacStep(0, 40000 + EvModelSender.HVAC_HOLD_MS) == EvModelSender.HVAC_OFF,
                "hvac: off sent after the hold");
        check(EvModelSender.hvacStep(on, 200000) == EvModelSender.HVAC_OFF, "hvac: brief on ignored");
        check(EvModelSender.hvacStep(0, 201000) == EvModelSender.HVAC_OFF, "hvac: still off");
        EvModelSender.resetHvac();
    }

    public static void main(String[] args) throws Exception {
        byte[] tmpl = java.util.Base64.getMimeDecoder().decode(EvModelTemplate.TEMPLATE_B64);
        check(EvModelSender.checkPlaceholders(tmpl), "template offsets match");
        checkVemV12(tmpl);

        // k = 1 is the identity
        byte[] same = EvModelSender.scaleTemplate(tmpl, REF);
        check(java.util.Arrays.equals(same, tmpl), "k = 1 leaves the template unchanged");

        // the owner's car: 62.9 kWh learned usable capacity
        int cap = 62900;
        byte[] msg = EvModelSender.scaleTemplate(tmpl, cap);
        checkScaled(tmpl, msg, cap);
        check(!EvModelSender.checkPlaceholders(msg), "scaled bytes differ from the template");
        check(java.util.Arrays.equals(EvModelSender.scaleTemplate(tmpl, cap), msg),
                "deterministic");

        // 28 -> 100%. Reference-pack physics scaled by k = 0.8127 (same power
        // at the same SOC): 175 kW 39.67 min, 200 kW 39.01 with the 135 kW
        // 53-80% plateau (38.35 / 37.67 at 160 kW). Maps showed 16 min with
        // the old (from-empty, unscaled) tables; 28.5 / 32.9 with the
        // 2022-23 top end.
        double m175 = minutes(msg, 175000, cap, 28, 100);
        double m200 = minutes(msg, 200000, cap, 28, 100);
        double old175 = minutes(tmpl, 175000, cap, 28, 100);
        double old200 = minutes(tmpl, 200000, cap, 28, 100);
        System.out.printf("28->100%% at %d Wh: 175 kW %.1f min (unscaled %.1f), 200 kW %.1f min (unscaled %.1f)%n",
                cap, m175, old175, m200, old200);
        check(Math.abs(m175 - 39.67) < 0.3, "28->100% on 175 kW ~39.7 min, got " + m175);
        check(Math.abs(m200 - 39.01) < 0.3, "28->100% on 200 kW ~39.0 min, got " + m200);
        // and the taper: 80 -> 100% (reference 31.9 min on any charger
        // >= ~60 kW: the taper is below the charger limit)
        double t175 = minutes(msg, 175000, cap, 80, 100);
        double t200 = minutes(msg, 200000, cap, 80, 100);
        System.out.printf("80->100%%: 175 kW %.1f min, 200 kW %.1f min; 10->80%% 350 kW %.1f min%n",
                t175, t200, minutes(msg, 350000, cap, 10, 80));
        check(Math.abs(t175 - 25.96) < 0.3, "80->100% on 175 kW ~26.0 min, got " + t175);
        check(Math.abs(t200 - 25.96) < 0.3, "80->100% on 200 kW ~26.0 min, got " + t200);

        // Top-end anchors: the car's own charge-time estimate on a 350 kW
        // charger (start 44%: 80% at 21 min, 90% at 29, 100% at 47), owner-
        // confirmed realistic: 80->90% = 8 min, 90->100% = 18 min at the
        // learned 62.9 kWh.
        double a1 = minutes(msg, 350000, cap, 80, 90);
        double a2 = minutes(msg, 350000, cap, 90, 100);
        System.out.printf("350 kW: 80->90%% %.2f min, 90->100%% %.2f min, 44->100%% %.2f min%n",
                a1, a2, minutes(msg, 350000, cap, 44, 100));
        check(Math.abs(a1 - 8.0) < 0.3, "80->90% on 350 kW ~8 min, got " + a1);
        check(Math.abs(a2 - 18.0) < 0.3, "90->100% on 350 kW ~18 min, got " + a2);
        // same top end on a 150 kW charger (the taper is below its limit)
        double b1 = minutes(msg, 150000, cap, 80, 90);
        double b2 = minutes(msg, 150000, cap, 90, 100);
        check(Math.abs(b1 - a1) < 0.1 && Math.abs(b2 - a2) < 0.1,
                "150 kW top end = 350 kW top end: " + b1 + " / " + b2);
        // bulk: 10->80% on 350 kW = 19.02 min reference x k (135 kW from 53%)
        double bulk = minutes(msg, 350000, cap, 10, 80);
        check(Math.abs(bulk - 15.46) < 0.3, "10->80% on 350 kW ~15.5 min, got " + bulk);
        // a 2022 EV6's stop (issue #13): 45.6 -> 82.9% on 350 kW at 61.7 kWh
        // took 12.8 min; the model says ~10.7 (9.4 with the 160 kW plateau)
        byte[] ev6 = EvModelSender.scaleTemplate(tmpl, 61700);
        double e6 = minutes(ev6, 350000, 61700, 45.6, 82.9);
        check(Math.abs(e6 - 10.74) < 0.3, "EV6 45.6->82.9% on 350 kW ~10.7 min, got " + e6);
        // AC: 10.9 kW row at 0.89 (a 2022 EV6: 40 -> 99.5% in 249 min at 64 kWh)
        byte[] ac = EvModelSender.scaleTemplate(tmpl, 64000);
        double acm = minutes(ac, 10900, 64000, 40, 99.5);
        check(Math.abs(acm - 236) < 3, "AC 10.9 kW 40->99.5% ~236 min, got " + acm);

        // capacity = energy at 100% display: the BMS energy reaches 0 at
        // display ENERGY_ZERO_PCT. A 2022 EV6 (fit: 649 Wh/% x (SOC - 2.32))
        // has 63.4 kWh at 100%; energy / SOC alone gave 62.4 at 60%, 59.7 at 30%.
        float zero = EvModelTemplate.ENERGY_ZERO_PCT;
        check(zero == 2.3f, "the energy line reaches 0 at display 2.3%");
        for (int half : new int[] {60, 120, 200}) {
            int wh = Math.round(649f * (half / 2f - 2.32f));
            float c = EvModelSender.capacitySample(wh, half);
            check(Math.abs(c - 63400) < 150, "capacity from " + half / 2 + "% = 63.4 kWh, got " + c);
        }
        check(EvModelSender.capacitySample(1000, 4) < 0, "no sample at or under the zero point");
        // no energy reading: the energy from the SOC follows the same line, and
        // near empty the logs of a car driven to 0% (issue #43: 2.0 kWh of 70 at 3%)
        check(EvModelSender.currentEnergyWh(60, 12345, 63400) == 12345, "a reading is used as it is");
        int at30 = EvModelSender.currentEnergyWh(60, -1, 63400);
        check(Math.abs(at30 - 649 * (30 - 2.32)) < 100, "no reading at 30%: ~18.0 kWh, got " + at30);
        int at3 = EvModelSender.currentEnergyWh(6, -1, 70000);
        check(Math.abs(at3 - 1940) < 100, "no reading at 3%: ~1.9 kWh, got " + at3);
        check(EvModelSender.currentEnergyWh(0, -1, 70000) == 500, "0%: the smallest energy Maps takes");
        check(EvModelSender.currentEnergyWh(200, -1, 70000) == 70000, "100%: the capacity");

        // road load per model from the product id
        check(EvModelSender.carIndex("CVEV.USA.0000.V015.012.260507") >= 0, "EV6 has its own road load");
        int i6 = EvModelSender.carIndex("CVEV.USA.0000.V015.012.260507");
        check(EvModelTemplate.CAR_ROAD_A_N[i6] == 180f && EvModelTemplate.CAR_ROAD_C_N[i6] == 0.4f,
                "EV6: A 180 N, C 0.40");
        int i5 = EvModelSender.carIndex("NEEV23.USA.0000.V015.012.260507");
        check(i5 >= 0 && EvModelTemplate.CAR_ROAD_A_N[i5] == 190f && EvModelTemplate.CAR_ROAD_C_N[i5] == 0.4f,
                "Ioniq 5 (2023): A 190 N, C 0.40");
        check(EvModelSender.carIndex("NEEV.CAN.0000.V015.010.260206") == i5
                && EvModelSender.carIndex("NEEV23SE.USA.0000.V015.012.260507") == i5, "every Ioniq 5 build: the same");
        int i6e = EvModelSender.carIndex("CEEV.USA.0000.V016.010.260903");
        check(i6e >= 0 && i6e != i5 && EvModelTemplate.CAR_ROAD_A_N[i6e] == 175f && EvModelTemplate.CAR_ROAD_C_N[i6e] == 0.3f,
                "Ioniq 6: its own estimate, A 175 N, C 0.30");
        check(EvModelSender.carIndex("OSEV.USA.0000.V015.012.260507") < 0, "Kona Electric: the template's");
        check(EvModelSender.carIndex("") < 0 && EvModelSender.carIndex(null) < 0, "unknown product: the template's");

        // Supercharger rows (250 kW V3, 325 kW "V3.5"): ~500 V, boost-limited
        // flat 97 kW charger-side (x 0.95 into the pack) to 90% SOC.
        double flat = 0.40 * cap / (97000 * 0.95) * 60;  // minutes per 40% SOC
        for (long sc : new long[] {250000, 325000}) {
            double sc1 = minutes(msg, sc, cap, 10, 50);
            double sc2 = minutes(msg, sc, cap, 50, 90);
            System.out.printf("%d kW Supercharger: 10->80%% %.2f min%n",
                    sc / 1000, minutes(msg, sc, cap, 10, 80));
            check(Math.abs(sc1 - sc2) < 0.2, sc + " row flat to 90% SOC: " + sc1 + " vs " + sc2);
            check(Math.abs(sc1 - flat) < 0.2, sc + " row at 97 kW: " + sc1 + " vs " + flat);
        }
        // the 800 V rows bracketing them stay on the full-speed curve
        double full = minutes(msg, 350000, cap, 10, 80);
        for (long br : new long[] {330000, 320000, 260000, 240000}) {
            double m = minutes(msg, br, cap, 10, 80);
            check(Math.abs(m - full) < 0.05, br + " row = 350 kW row: " + m + " vs " + full);
        }

        // the largest capacity the sender accepts (CAP_MAX_WH): no overflow
        checkScaled(tmpl, EvModelSender.scaleTemplate(tmpl, 90000), 90000);
        checkScaled(tmpl, EvModelSender.scaleTemplate(tmpl, 30000), 30000);

        System.out.println("passed: " + passed + ", failed: " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
