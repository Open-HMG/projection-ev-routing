package com.google.android.projection.protocol;

/**
 * The car's CAN database generation (HEV getCanDBGenerationInfo), and so which signals
 * this mod reads. The car's own apps (the EV app, navigation, the launcher, settings)
 * choose their signals by it; so does this mod, instead of by model code.
 *
 * E-GMP cars (Ioniq 5, Ioniq 6, EV6) report 2: everything here was built on them. Below 2
 * (older(): the Hyundai Creta Electric is one) the car reads its EV signals the older way,
 * as its own EV app does:
 *  - HEV BMS_EVENERGYCAPA (0x35), the pack's nominal size, is in 1 Wh steps, not 2
 *    (packWhPerUnit; where the car's remaining energy and SOC say which, they decide;
 *    on generation 2 it's always 2, as the car's own apps read it);
 *  - the range the cluster shows may not come in the navigation battery packet; it's
 *    HEV ADDED_DIST_DATC_OFF (0x26) then (EvCar.rangeKm);
 *  - HEV DATC_CLMTPWRCNSMPTN_W (0x4f), the climate's power, isn't sent: climate on/off
 *    comes from the climate control's state (EvModelSender.hvacFromClimate), and the
 *    climate's power from the consumption screen's own input, HEV PWR_E_COMPRESSOR
 *    (0x2a), 10 W steps (EvModelSender.auxDrainRawW, RoadLearn.climateW).
 * Not known (an HMG-API whose map for this car doesn't have the point yet, the NEMESIS
 * build, or the HEV service not answering yet): as E-GMP, as before. The Creta Electric
 * answers 0 (read on the car, 260902).
 *
 * The HEV service holds -1 until MICOM's initial car info arrives at boot (HEVService starts
 * it at -1 and sets it once in onMicomReady, from InitialCarInfo's CAN DB generation; stock
 * 260902), and -1 reads as not known here. So a 0 is the car's own answer, not a default.
 * It's still read again every REFRESH_MS, not once, in case MICOM's info comes again after a
 * MICOM restart. A failed read keeps the last answer.
 */
final class CanDb {
    /** where the generation comes from (the HMG-API build: its hook point); -1 if it can't say yet */
    interface Source {
        int read();
    }

    static final int UNKNOWN = -1;
    /** the first generation that reads the E-GMP way */
    static final int EGMP = 2;
    /** between tries while the source can't say */
    static final long RETRY_MS = 10000;
    /** how long an answer is used before it's read again */
    static final long REFRESH_MS = 60000;

    private static volatile Source sSource;
    private static volatile int sGeneration = UNKNOWN;
    private static volatile long sTriedAt;
    private static volatile long sReadAt;

    private CanDb() {
    }

    static void source(Source s) {
        sSource = s;
        sGeneration = UNKNOWN;
        sTriedAt = 0;
        sReadAt = 0;
    }

    /** host tests: the generation as if just read */
    static void set(int generation) {
        sGeneration = generation < 0 ? UNKNOWN : generation;
        sReadAt = android.os.SystemClock.elapsedRealtime();
    }

    /** host tests: as if REFRESH_MS had passed since the last read and try */
    static void expireForTest() {
        sReadAt = 0;
        sTriedAt = 0;
    }

    /**
     * The generation, UNKNOWN until the source has said. An answer is used for REFRESH_MS,
     * then read again; a read that fails keeps the last answer (tried again after RETRY_MS).
     */
    static int generation() {
        int g = sGeneration;
        Source s = sSource;
        if (s == null) {
            return g;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if ((g >= 0 && sReadAt != 0 && now - sReadAt < REFRESH_MS)
                || (sTriedAt != 0 && now - sTriedAt < RETRY_MS)) {
            return g;
        }
        sTriedAt = now;
        int r;
        try {
            r = s.read();
        } catch (Throwable t) {
            r = UNKNOWN;
        }
        if (r >= 0) {
            sGeneration = r;
            sReadAt = now;
            return r;
        }
        return g;
    }

    /** below generation 2: the older signals (see above). False while not known. */
    static boolean older() {
        int g = generation();
        return g >= 0 && g < EGMP;
    }

    /** Wh per HEV BMS_EVENERGYCAPA (0x35) unit by generation: 2 (E-GMP: 38700 on a 77.4 kWh Ioniq 5), 1 below 2 (51400 on a 51.4 kWh Creta) */
    static int packWhPerUnit() {
        return older() ? 1 : 2;
    }

    /**
     * Wh per BMS_EVENERGYCAPA unit for this reading: the step whose pack agrees with the size
     * the car's own remaining energy and SOC imply (impliedWh: ENERGYMAP in its 2 Wh steps /
     * SOC; -1 when not known), else by generation (packWhPerUnit()). The usable energy is
     * below the nominal and, on every pack seen, well above three quarters of it (E-GMP about
     * 95 %; in 133,908 rows of a Creta's logs at 20 % SOC or more 83-94 %), so the two steps
     * part at 1.5 x the raw value: a 51.4 kWh Creta (51400) implies about 46 kWh, a 77.4 kWh
     * Ioniq 5 (38700) about 74. A car below generation 2 whose pack does count in 2 Wh steps
     * is read right this way too. On generation 2 it's always 2, as the car's own apps read
     * it: a worn pack, or a low ENERGYMAP reading, mustn't halve an E-GMP pack and turn the
     * model off for the session.
     */
    static int packWhPerUnit(int nominalRaw, int impliedWh) {
        if (generation() >= EGMP) {
            return 2;
        }
        if (nominalRaw > 0 && impliedWh > 0) {
            return impliedWh < nominalRaw * 3L / 2 ? 1 : 2;
        }
        return packWhPerUnit();
    }

    static String describe() {
        int g = generation();
        return g < 0 ? "CAN database generation not known (read as E-GMP)"
                : "CAN database generation " + g + (g < EGMP ? " (older signals)" : "");
    }
}
