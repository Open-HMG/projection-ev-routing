package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.List;

/** SocCurve: the battery % curve message, decoded the way Google Maps reads it. */
public final class SocCurveTest {
    static int fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) fail = 1;
    }

    /** {field, wire, value} for each field: length-delimited or fixed32 */
    static List<Object[]> fields(byte[] b, int from, int to) {
        List<Object[]> out = new ArrayList<Object[]>();
        int i = from;
        while (i < to) {
            long key = 0;
            int sh = 0;
            while (true) {
                int c = b[i++] & 0xff;
                key |= (long) (c & 0x7f) << sh;
                sh += 7;
                if ((c & 0x80) == 0) break;
            }
            int field = (int) (key >>> 3), wire = (int) (key & 7);
            byte[] v;
            if (wire == 2) {
                int len = 0;
                sh = 0;
                while (true) {
                    int c = b[i++] & 0xff;
                    len |= (c & 0x7f) << sh;
                    sh += 7;
                    if ((c & 0x80) == 0) break;
                }
                v = java.util.Arrays.copyOfRange(b, i, i + len);
                i += len;
            } else if (wire == 5) {
                v = java.util.Arrays.copyOfRange(b, i, i + 4);
                i += 4;
            } else if (wire == 0) {
                int from0 = i;
                while ((b[i++] & 0x80) != 0) { }
                v = java.util.Arrays.copyOfRange(b, from0, i);
            } else {
                throw new IllegalStateException("wire " + wire);
            }
            out.add(new Object[] {field, wire, v});
        }
        return out;
    }

    static List<Object[]> fields(byte[] b) {
        return fields(b, 0, b.length);
    }

    static float f32(byte[] v) {
        return Float.intBitsToFloat((v[0] & 0xff) | (v[1] & 0xff) << 8 | (v[2] & 0xff) << 16 | (v[3] & 0xff) << 24);
    }

    /** the whole 0x8003 message -> [x0, y0, x1, y1, ...], as Maps gets it: field 26, its field 1 = cdpz */
    static float[] points(byte[] msg) {
        check("0x8003", (msg[0] & 0xff) == 0x80 && msg[1] == 3);
        List<Object[]> batch = fields(msg, 2, msg.length);
        check("one SensorBatch field: 26", batch.size() == 1 && (Integer) batch.get(0)[0] == 26);
        List<Object[]> wrap = fields((byte[]) batch.get(0)[2]);
        check("field 26 = {1: cdpz}", wrap.size() == 1 && (Integer) wrap.get(0)[0] == 1);
        List<Object[]> cdpz = fields((byte[]) wrap.get(0)[2]);
        check("cdpz = {1: cdqu}", cdpz.size() == 1 && (Integer) cdpz.get(0)[0] == 1);
        List<Object[]> pts = fields((byte[]) cdpz.get(0)[2]);
        float[] out = new float[pts.size() * 2];
        for (int k = 0; k < pts.size(); k++) {
            if ((Integer) pts.get(k)[0] != 4) check("cdqu: only field 4", false);
            for (Object[] f : fields((byte[]) pts.get(k)[2])) {
                if ((Integer) f[0] == 3) out[2 * k] = f32((byte[]) f[2]);
                if ((Integer) f[0] == 4) out[2 * k + 1] = f32((byte[]) f[2]);
            }
        }
        return out;
    }

    static int varint(byte[] v) {
        int r = 0, sh = 0;
        for (byte c : v) {
            r |= (c & 0x7f) << sh;
            sh += 7;
        }
        return r;
    }

    /** cdqu's fields: {1 charger %, 2 destination %, count of 4 points}; -1 where absent */
    static int[] cdqu(byte[] msg) {
        List<Object[]> batch = fields(msg, 2, msg.length);
        List<Object[]> wrap = fields((byte[]) batch.get(0)[2]);
        List<Object[]> cdpz = fields((byte[]) wrap.get(0)[2]);
        int[] out = {-1, -1, 0};
        for (Object[] f : fields((byte[]) cdpz.get(0)[2])) {
            int n = (Integer) f[0];
            if (n == 1 && (Integer) f[1] == 0) out[0] = varint((byte[]) f[2]);
            else if (n == 2 && (Integer) f[1] == 0) out[1] = varint((byte[]) f[2]);
            else if (n == 4) out[2]++;
            else check("cdqu: unexpected field " + n, false);
        }
        return out;
    }

    /** Maps' rules: 0 < x < 100, 0 <= y <= 100, x rising, y not falling */
    static boolean mapsKeepsAll(float[] p) {
        for (int k = 0; k < p.length / 2; k++) {
            float x = p[2 * k], y = p[2 * k + 1];
            if (!(x > 0f && x < 100f && y >= 0f && y <= 100f)) return false;
            if (k > 0 && (x <= p[2 * k - 2] || y < p[2 * k - 1])) return false;
        }
        return true;
    }

    /** the % Maps shows for an energy (% of capacity): linear between the points, (0, 0) and (100, 100) at the ends */
    static float mapsShows(float raw, float[] p) {
        float x0 = 0f, y0 = 0f;
        for (int k = 0; k <= p.length / 2; k++) {
            boolean end = k == p.length / 2;
            float x1 = end ? 100f : p[2 * k], y1 = end ? 100f : p[2 * k + 1];
            if (raw <= x1) return y0 + (y1 - y0) * (raw - x0) / (x1 - x0);
            x0 = x1;
            y0 = y1;
        }
        return 100f;
    }

    /** the curve's points without points()' checks printed for every SOC */
    static float[] curve(float raw, float shown) {
        float[][] p = SocCurve.points(raw, shown);
        float[] out = new float[2 * p[0].length];
        for (int i = 0; i < p[0].length; i++) {
            out[2 * i] = p[0][i];
            out[2 * i + 1] = p[1][i];
        }
        return out;
    }

    /** a 2025 Ioniq 6 driven to 0% (issue #43): display %, and the energy's median % of capacity there */
    static final float[][] IONIQ6 = {{1f, 0.77f}, {2f, 1.58f}, {3f, 2.74f}, {4f, 3.59f}, {5f, 4.47f}, {5.5f, 5f},
            {7f, 6.33f}, {10f, 9.19f}, {20f, 18.73f}};

    /** a 2023 EV6 (issue #45): display %, and the energy's median % of capacity there */
    static final float[][] EV6 = {{8.5f, 7.88f}, {9f, 8.35f}, {10f, 8.95f}, {12f, 11.12f}, {13f, 12.28f}, {15f, 14f}, {17f, 16.04f},
            {20f, 18.68f}, {21f, 19.68f}, {21.5f, 20.19f}, {25f, 23.61f}, {30f, 28.52f}, {50f, 48.67f}, {80f, 79.47f}};

    static void ev6() {
        float now = 0f, half = 0f, charged = 0f;
        int n = EV6.length;
        for (int i = 0; i < n - 2; i++) {
            float[] p = curve(EV6[i][1], EV6[i][0]);
            now = Math.max(now, Math.abs(mapsShows(EV6[i][1], p) - EV6[i][0]));
            half = Math.max(half, Math.abs(mapsShows(EV6[n - 2][1], p) - 50f));
            charged = Math.max(charged, Math.abs(mapsShows(EV6[n - 1][1], p) - 80f));
        }
        check("EV6 log, 8.5-30%: Maps shows the display now (" + now + ")", now < 0.1f);
        check("EV6 log, 8.5-30%: 50% after a charge within 2 (" + half + ")", half < 2f);
        check("EV6 log, 8.5-30%: 80% after a charge within 3 (" + charged + ")", charged < 3f);
    }

    /** a made-up car on the straight line (offset 2.32) all the way down, where the real ones leave it */
    static float straight(float shown) {
        return (shown - 2.32f) * 100f / 97.68f;
    }

    /** its low reading mustn't stretch the curve above it */
    static void straightLow() {
        float now = 0f, charged = 0f, half = 0f, falls = 101f;
        boolean kept = true, mono = true;
        for (float d = 100f; d >= 3f; d -= 0.5f) {
            float raw = straight(d);
            float[] p = curve(raw, d);
            kept &= mapsKeepsAll(p);
            float s = mapsShows(raw, p);
            mono &= s <= falls;
            falls = s;
            now = Math.max(now, Math.abs(s - d));
            if (d <= 50f) {
                charged = Math.max(charged, Math.abs(mapsShows(straight(80f), p) - 80f));
                half = Math.max(half, Math.abs(mapsShows(straight(50f), p) - 50f));
            }
        }
        check("straight line, 3-100%: Maps shows the display now (" + now + "), and it never rises", now < 0.1f && mono);
        check("straight line, 3-50%: 80% after a charge is 80 (" + charged + ")", charged < 0.5f);
        check("straight line, 3-50%: 50% after a charge is 50 (" + half + ")", half < 0.5f);
        check("straight line: Maps keeps every point", kept);
        // any pair a car could send, right or wrong: 13 points Maps keeps
        boolean all = true;
        for (float raw = 0f; raw <= 101f; raw += 0.25f) {
            for (float d = 0f; d <= 100f; d += 0.5f) {
                float[] p = curve(raw, d);
                all &= p.length == 26 && mapsKeepsAll(p);
            }
        }
        check("every (energy %, display %): 13 points, all kept by Maps", all);
    }

    static void nearEmpty() {
        float now = 0f, ahead = 0f, charged = 0f;
        for (float[] r : IONIQ6) {
            now = Math.max(now, Math.abs(mapsShows(r[1], curve(r[1], r[0])) - r[0]));
            ahead = Math.max(ahead, Math.abs(mapsShows(r[1], curve(48.65f, 50f)) - r[0]));
            charged = Math.max(charged, Math.abs(mapsShows(79.48f, curve(r[1], r[0])) - 80f));
        }
        check("Ioniq 6 log, 1-20%: Maps within 0.5 of the display now (" + now + ")", now < 0.5f);
        check("the same as an arrival % planned from 50%: within 1 (" + ahead + ")", ahead < 1f);
        check("80% after a charge, planned from 1-20%: within 1 (" + charged + ")", charged < 1f);

        // drain a 70 kWh pack 100% -> 0%, with the energy reading and with it missing
        int cap = 70000;
        for (int missing = 0; missing < 2; missing++) {
            float last = 101f, off = 0f;
            boolean falls = true;
            for (int half = 200; half >= 0; half--) {
                int real = Math.round(EvModelSender.rawPct(half / 2f) * cap / 100f);
                int wh = EvModelSender.currentEnergyWh(half, missing == 1 ? -1 : real, cap);
                float raw = wh * 100f / cap, shows = mapsShows(raw, curve(raw, half / 2f));
                falls &= shows <= last;
                last = shows;
                if (half >= 2) off = Math.max(off, Math.abs(shows - half / 2f));
            }
            String how = missing == 1 ? "energy reading missing" : "energy reading OK";
            check("draining, " + how + ": Maps' % never rises", falls);
            check("draining, " + how + ": within 0.5 of the display (" + off + ")", off < 0.5f);
        }
    }

    public static void main(String[] a) {
        nearEmpty();
        ev6();
        straightLow();
        float[] p = points(SocCurve.message(60.3f, 61f));
        check("13 points", p.length == 26);
        check("Maps keeps every point", mapsKeepsAll(p));
        float z = SocCurve.ZERO_PCT;
        check("the energy line reaches 0 at display 2.3%", z == 2.3f);
        check("raw 1% shows ~1.1%: the offset fades out near empty", Math.abs(p[1] - (z / 20f + (61f - z) / 60.3f)) < 0.01f);
        check("raw 60% shows ~60.7% (through the car's 60.3 -> 61)", Math.abs(p[2 * 7 + 1] - (z + (61f - z) / 60.3f * 60f)) < 0.01f);
        float[] low = points(SocCurve.message(2f, 4f));
        check("raw under 20%: the plain line above it", Math.abs(low[2 * 6 + 1] - (z + (100f - z) / 100f * 50f)) < 0.01f && mapsKeepsAll(low));
        float[] hi = points(SocCurve.message(90f, 99.5f));
        check("a steep curve is clamped at 100 and still kept", mapsKeepsAll(hi) && hi[hi.length - 1] == 100f);

        // the EV trip settings (cdqu 1 and 2)
        check("curve only: the same bytes as before", java.util.Arrays.equals(SocCurve.message(60.3f, 61f),
                SocCurve.message(60.3f, 61f, true, 0, 0)));
        int[] t = cdqu(SocCurve.message(60.3f, 61f, true, 15, 30));
        check("curve + targets: charger 15%, destination 30%, 13 points", t[0] == 15 && t[1] == 30 && t[2] == 13);
        t = cdqu(SocCurve.message(0f, 0f, false, 10, 0));
        check("targets only: charger 10%, no destination, no points", t[0] == 10 && t[1] == -1 && t[2] == 0);
        t = cdqu(SocCurve.message(0f, 0f, false, 0, 80));
        check("destination only", t[0] == -1 && t[1] == 80 && t[2] == 0);
        t = cdqu(SocCurve.message(50f, 51f, true, 99, 150));
        check("clamped: charger to 50%, destination to 100%", t[0] == 50 && t[1] == 100);
        t = cdqu(SocCurve.message(50f, 51f, true, -5, 0));
        check("negative = not sent", t[0] == -1 && t[1] == -1);
        System.exit(fail);
    }
}
