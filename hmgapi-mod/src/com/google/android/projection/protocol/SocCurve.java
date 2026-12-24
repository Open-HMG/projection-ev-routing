package com.google.android.projection.protocol;

/**
 * The battery % curve: Android Auto sensor 26, so Google Maps' battery percentages
 * match the car's own.
 *
 * Maps (26.44) registers a handler for its car sensor 25 and reads it as cdpz {1: cdqu
 * {4[]: cdqt {3: float raw %, 4: float shown %}}}. Every battery percent it shows goes
 * through it (current level, arrival at stops and the destination, its 0 % checks): raw
 * % = energy / capacity x 100, then linear between the points, with (0, 0) and
 * (100, 100) assumed at the ends. It keeps a point only if 0 < raw < 100 and
 * 0 <= shown <= 100, raw rising and shown not falling.
 *
 * Maps' sensor numbers aren't the wire's: its 25 arrives on the wire as SensorBatch
 * field 26 (Open Android Auto's RAW_EV_TRIP_SETTINGS {1: bytes}), with cdpz inside field
 * 1. Found on a US Ioniq 5 (2026-11-10): a curve adding 20 points showed in Maps that
 * way, and not as field 25 or as an unwrapped field 26.
 *
 * On E-GMP Maps' own percent (energy / capacity) reads up to 2 points under the car's.
 * The curve adds that offset (ZERO_PCT, fading to 0 near empty) and passes through the car's
 * current (raw, display) pair. Below 20 % that pair sets only the offset down there, not the
 * slope of the whole curve: how the offset fades differs by car (an Ioniq 6's is about 1 at
 * 8 %, an EV6's still 2.3), and stretched to 100 % a point of it is ten.
 */
final class SocCurve {
    /** the SensorBatch field (and sensor type the library must accept) */
    static final int SENSOR = 26;
    static final float ZERO_PCT = EvModelTemplate.ENERGY_ZERO_PCT;
    static final float[] RAW_POINTS = {1f, 5f, 10f, 20f, 30f, 40f, 50f, 60f, 70f, 80f, 90f, 95f, 99f};

    private SocCurve() {
    }

    /** display % over the energy's own %: ZERO_PCT, fading to 0 below ENERGY_ZERO_RAMP_PCT */
    static float offset(float raw) {
        return ZERO_PCT * Math.min(1f, raw / EvModelTemplate.ENERGY_ZERO_RAMP_PCT);
    }

    /** below this energy % the current pair sets the offset near empty, from there up the slope */
    static final float LOW_RAW = EvModelTemplate.ENERGY_ZERO_RAMP_PCT;
    /** under this energy % (and with a display % that can't be right) the pair isn't used */
    static final float MIN_RAW = 0.5f;

    /**
     * The curve's points {raw %, shown %}: offset + a line through (rawNow, shownNow), clamped,
     * not falling. Below LOW_RAW the line keeps its default slope; the RAW_POINTS entry nearest
     * to rawNow moves there, and the offset goes from 0 at empty through the car's own now to
     * ZERO_PCT at the first point from LOW_RAW up.
     */
    static float[][] points(float rawNow, float shownNow) {
        float[] x = RAW_POINTS.clone(), y = new float[x.length];
        float slope = (100f - ZERO_PCT) / 100f, offNow = 0f;
        boolean low = false;
        if (rawNow >= LOW_RAW && rawNow <= 100f && shownNow > ZERO_PCT && shownNow <= 100f) {
            slope = (shownNow - ZERO_PCT) / rawNow;
        } else if (rawNow >= MIN_RAW && rawNow < LOW_RAW && shownNow <= 100f
                && (shownNow > 0f || shownNow == 0f && rawNow < 1f)) {   // 0 % on the dash: the energy sent is never quite 0
            low = true;
            offNow = shownNow - slope * rawNow;
            int near = 0;
            for (int i = 1; i < x.length; i++) {
                if (Math.abs(x[i] - rawNow) < Math.abs(x[near] - rawNow)) near = i;
            }
            x[near] = rawNow;
        }
        float full = LOW_RAW;   // the first point past the car's own from which the offset is whole
        for (int i = x.length - 1; low && i >= 0 && x[i] >= LOW_RAW; i--) full = x[i];
        float last = 0f;
        for (int i = 0; i < x.length; i++) {
            float off = !low ? offset(x[i])
                    : x[i] <= rawNow ? offNow * x[i] / rawNow
                    : x[i] >= full ? ZERO_PCT
                    : offNow + (ZERO_PCT - offNow) * (x[i] - rawNow) / (full - rawNow);
            last = y[i] = Math.max(last, Math.min(100f, Math.max(0f, off + slope * x[i])));
        }
        return new float[][] {x, y};
    }

    /** the whole 0x8003 message: SensorBatch {26: {1: cdpz}}, the curve only */
    static byte[] message(float rawNow, float shownNow) {
        return message(rawNow, shownNow, true, 0, 0);
    }

    /** Settings limits: minimum arrival % at charging stops, target arrival % at the destination. 0: Maps' own. */
    static final int CHARGER_PCT_MAX = 50, DEST_PCT_MAX = 100;

    static int clampPct(int pct, int max) {
        return pct <= 0 ? 0 : Math.min(pct, max);
    }

    /**
     * The whole 0x8003 message: SensorBatch {26: {1: cdpz}}, cdpz = {1: cdqu}. cdqu's
     * other two fields are the EV trip settings (Maps 26.44: awfg.b()/c(), named in its
     * vehicle profile's toString): 1 = minimumArrivalBatteryPercentageForChargingStops,
     * 2 = targetArrivalBatteryPercentageForDestination. Maps uses each when it is > 0,
     * ahead of the user's own setting; left out (0), Maps keeps the user's. With curve
     * false the points are left out (Maps then clears any curve it had and uses its own %).
     */
    static byte[] message(float rawNow, float shownNow, boolean curve, int chargerPct, int destPct) {
        Buf cdqu = new Buf();
        chargerPct = clampPct(chargerPct, CHARGER_PCT_MAX);
        destPct = clampPct(destPct, DEST_PCT_MAX);
        if (chargerPct > 0) {
            cdqu.tag(1, 0).varint(chargerPct);
        }
        if (destPct > 0) {
            cdqu.tag(2, 0).varint(destPct);
        }
        if (curve) {
            float[][] p = points(rawNow, shownNow);
            for (int i = 0; i < p[0].length; i++) {
                Buf pt = new Buf();
                pt.tag(3, 5).fixed32(Float.floatToIntBits(p[0][i]));
                pt.tag(4, 5).fixed32(Float.floatToIntBits(p[1][i]));
                cdqu.tag(4, 2).bytes(pt.toBytes());
            }
        }
        byte[] cdpz = new Buf().tag(1, 2).bytes(cdqu.toBytes()).toBytes();
        byte[] field = new Buf().tag(1, 2).bytes(cdpz).toBytes();
        Buf msg = new Buf();
        msg.raw(0x80).raw(0x03);
        msg.tag(SENSOR, 2).bytes(field);
        return msg.toBytes();
    }

    /** a tiny protobuf writer */
    static final class Buf {
        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();

        Buf raw(int b) {
            out.write(b);
            return this;
        }

        Buf varint(long v) {
            while ((v & ~0x7fL) != 0) {
                out.write((int) ((v & 0x7f) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
            return this;
        }

        Buf tag(int field, int wire) {
            return varint(((long) field << 3) | wire);
        }

        Buf fixed32(int v) {
            for (int i = 0; i < 4; i++) {
                out.write((v >>> (8 * i)) & 0xff);
            }
            return this;
        }

        Buf bytes(byte[] b) {
            varint(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }
}
