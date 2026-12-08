package com.google.android.projection.protocol;

/**
 * CanDb: what the mod reads differently below CAN database generation 2 (values from a
 * Creta Electric's logs), and generation 2 (E-GMP) or a generation not known as before.
 */
public final class CanDbTest {
    static int fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) fail = 1;
    }

    public static void main(String[] a) {
        // the generation and where it comes from
        CanDb.source(null);
        check("no source (the NEMESIS build): not known, read as E-GMP",
                CanDb.generation() == CanDb.UNKNOWN && !CanDb.older() && CanDb.packWhPerUnit() == 2);
        final int[] calls = {0};
        final int[] answer = {-1};
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                calls[0]++;
                return answer[0];
            }
        });
        check("the source can't say yet (map without the point, HEV service not up): as E-GMP", !CanDb.older());
        check("... and isn't asked again within RETRY_MS", CanDb.generation() == CanDb.UNKNOWN && calls[0] == 1);
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                calls[0]++;
                return 1;
            }
        });
        calls[0] = 0;
        check("generation 1: the older signals", CanDb.generation() == 1 && CanDb.older() && CanDb.packWhPerUnit() == 1);
        CanDb.older();
        check("known: not read again within REFRESH_MS", calls[0] == 1);
        final int[] seq = {0};
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                return seq[0]++ == 0 ? 0 : 2;
            }
        });
        check("0 at first (the Creta's answer, and an int's default)", CanDb.generation() == 0 && CanDb.older());
        CanDb.expireForTest();
        check("read again after REFRESH_MS: 2 now, E-GMP from then on", CanDb.generation() == 2 && !CanDb.older());
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                return calls[0]++ == 0 ? 0 : -1;
            }
        });
        calls[0] = 0;
        CanDb.generation();
        CanDb.expireForTest();
        check("a failed read again keeps the last answer", CanDb.generation() == 0 && calls[0] == 2);
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                throw new IllegalStateException("HEV service gone");
            }
        });
        check("a source that fails: not known", CanDb.generation() == CanDb.UNKNOWN);
        CanDb.source(null);
        CanDb.set(2);
        check("generation 2 (E-GMP): as before", !CanDb.older() && CanDb.packWhPerUnit() == 2);
        CanDb.set(0);
        check("generation 0: older too", CanDb.older());

        // pack size: BMS_EVENERGYCAPA (0x35) in 1 Wh steps below 2
        EvCar.cacheHev(0x19, 110);
        CanDb.set(1);
        EvCar.cacheHev(0x35, 51400);
        check("below 2, 51400: 51.4 kWh, fits", EvCar.notAnEvWeFit() == null);
        EvCar.cacheHev(0x35, 42000);
        String why = EvCar.notAnEvWeFit();
        check("below 2, 42000: 42 kWh, outside the model's 50-90 as before (" + why + ")",
                "pack 42.0 kWh nominal, the model is for 50-90 kWh".equals(why));
        CanDb.set(2);
        EvCar.cacheHev(0x35, 51400);
        why = EvCar.notAnEvWeFit();
        check("generation 2, 51400: 102.8 kWh, off as before (" + why + ")",
                "pack 102.8 kWh nominal, the model is for 50-90 kWh".equals(why));
        EvCar.cacheHev(0x35, 38700);
        check("generation 2, 38700: 77.4 kWh, fits", EvCar.notAnEvWeFit() == null);
        CanDb.set(CanDb.UNKNOWN);
        check("not known, 38700: 77.4 kWh as before", EvCar.notAnEvWeFit() == null);

        // the step that agrees with the energy and SOC, where they're read
        check("steps: a Creta (51400, about 46 kWh usable) is 1 Wh", CanDb.packWhPerUnit(51400, 46144) == 1
                && CanDb.packWhPerUnit(51400, 42490) == 1 && CanDb.packWhPerUnit(51400, 48154) == 1);
        check("steps: an Ioniq 5 (38700, about 74 kWh) is 2 Wh", CanDb.packWhPerUnit(38700, 74000) == 2);
        check("steps: a 58 kWh E-GMP (29000, about 55 kWh) is 2 Wh", CanDb.packWhPerUnit(29000, 55000) == 2);
        CanDb.set(1);
        check("steps: below 2 but the energy says 2 Wh (a 64 kWh pack, 32000): 2", CanDb.packWhPerUnit(32000, 61000) == 2);
        check("steps: energy not known: by generation", CanDb.packWhPerUnit(51400, -1) == 1);
        CanDb.set(2);
        check("steps: generation 2 but the energy says 1 Wh: 1", CanDb.packWhPerUnit(51400, 46000) == 1);
        check("steps: generation 2, energy not known: 2", CanDb.packWhPerUnit(38700, -1) == 2);
        // through the EV check: ENERGYMAP (0x31, 2 Wh) and SOC (0x19, 0.5 %) cached
        CanDb.set(CanDb.UNKNOWN);
        EvCar.cacheHev(0x19, 152);      // 76 %
        EvCar.cacheHev(0x31, 17800);    // 35.6 kWh: about 46.8 kWh at 100 %
        EvCar.cacheHev(0x35, 51400);
        check("generation not known, a Creta's energy and SOC: 51.4 kWh, fits", EvCar.notAnEvWeFit() == null);
        EvCar.cacheHev(0x35, 32000);
        EvCar.cacheHev(0x31, 23200);    // 46.4 kWh at 76 %: about 61 kWh at 100 %
        CanDb.set(1);
        check("below 2 with a 2 Wh pack (32000 = 64 kWh): fits, not 32 kWh", EvCar.notAnEvWeFit() == null);
        EvCar.cacheHev(0x19, 18);       // 9 %: under 10 % too coarse, by generation
        String low = EvCar.notAnEvWeFit();
        check("... at 9 % SOC by generation: 32 kWh (" + low + ")", "pack 32.0 kWh nominal, the model is for 50-90 kWh".equals(low));
        EvCar.cacheHev(0x19, 110);
        EvCar.cacheHev(0x31, 0);
        CanDb.set(CanDb.UNKNOWN);

        // range: HEV ADDED_DIST_DATC_OFF bits 8-23 (values from a Creta's logs)
        check("0x26 37641: 147 km", EvCar.hevRangeKm(37641, 0) == 147);
        check("0x26 55820: 218 km", EvCar.hevRangeKm(55820, 0) == 218);
        check("bits 0-7 (climate-off extra) left out", EvCar.hevRangeKm((300 << 8) | 25, 0) == 300);
        check("hidden (DISPLAY_DTE_OFF 1): unknown", EvCar.hevRangeKm(37641, 1) == -1);
        check("0, unread or over 1000 km: unknown", EvCar.hevRangeKm(0, 0) == -1 && EvCar.hevRangeKm(-1, -1) == -1
                && EvCar.hevRangeKm(1001 << 8, 0) == -1);
        EvCar.cacheHev(0x26, 55820);
        EvCar.cacheHev(0x27, 0);
        CanDb.set(1);
        check("below 2, no navigation packet range: 0x26's", EvCar.rangeKm(60000) == 218);
        CanDb.set(2);
        check("generation 2: the navigation packet's only (none here)", EvCar.rangeKm(60000) == -1);
        CanDb.set(CanDb.UNKNOWN);
        check("not known: the navigation packet's only", EvCar.rangeKm(60000) == -1);

        // climate power not sent (0xffff): unknown, not 1.3 MW
        EvModelSender.resetHvac();
        check("hvac: 0xffff is unknown", EvModelSender.hvacStep(0xffff, 0) == EvModelSender.HVAC_UNKNOWN);

        // climate on/off from the climate control's state (OpSts, A/C, fan), as logged on a Creta
        float n = Float.NaN;
        check("running, A/C on: on", EvModelSender.hvacFromClimate(1, 1, 3) == EvModelSender.HVAC_ON
                && EvModelSender.hvacFromClimate(1, 1, 0) == EvModelSender.HVAC_ON);
        check("stopped: off, even with the fan drying the evaporator after switch-off", EvModelSender.hvacFromClimate(2, 0, 0) == EvModelSender.HVAC_OFF
                && EvModelSender.hvacFromClimate(2, 1, 3) == EvModelSender.HVAC_OFF);
        check("running, A/C and fan off: off", EvModelSender.hvacFromClimate(1, 0, 0) == EvModelSender.HVAC_OFF);
        check("running, A/C off, fan on (fan or heater): unknown", EvModelSender.hvacFromClimate(1, 0, 3) == EvModelSender.HVAC_UNKNOWN);
        check("not read, or OpSts 0: unknown", EvModelSender.hvacFromClimate(n, n, n) == EvModelSender.HVAC_UNKNOWN
                && EvModelSender.hvacFromClimate(0, 0, 0) == EvModelSender.HVAC_UNKNOWN
                && EvModelSender.hvacFromClimate(1, n, 3) == EvModelSender.HVAC_UNKNOWN);
        EvModelSender.resetHvac();
        check("held as before: first state at once, a change after the hold",
                EvModelSender.hvacHold(EvModelSender.hvacFromClimate(1, 1, 3), 0) == EvModelSender.HVAC_ON
                && EvModelSender.hvacHold(EvModelSender.hvacFromClimate(2, 1, 3), 1000) == EvModelSender.HVAC_ON
                && EvModelSender.hvacHold(EvModelSender.hvacFromClimate(2, 1, 3), 1000 + EvModelSender.HVAC_HOLD_MS) == EvModelSender.HVAC_OFF);
        EvModelSender.resetHvac();

        // the winter add-on's aux drain
        CanDb.set(2);
        EvCar.cacheHev(0x4f, 0xffff);
        EvCar.cacheHev(0x43, 0xffff);
        check("generation 2, neither sent: unknown", EvModelSender.auxDrainRawW() == -1);
        EvCar.cacheHev(0x43, 0);
        check("generation 2, climate not sent counts as none", EvModelSender.auxDrainRawW() == 0);
        check("screen power: LO, fan 9 is 0.96 + 0.52 kW, as the screen showed", EvModelSender.screenAuxW(96, 52) == 1480);
        check("screen power: climate off is the electronics alone", EvModelSender.screenAuxW(0, 23) == 230);
        check("screen power: unknown unless both are read", EvModelSender.screenAuxW(-1, 23) == -1
                && EvModelSender.screenAuxW(96, 0xffff) == -1 && EvModelSender.screenAuxW(0xffff, 23) == -1);
        EvCar.cacheHev(0x2a, 45);
        EvCar.cacheHev(0x24, 32);
        check("generation 2: 0x2a + 0x24 not used", EvModelSender.auxDrainRawW() == 0);
        CanDb.set(1);
        check("below 2: from 0x2a + 0x24, not 0x4f", EvModelSender.auxDrainRawW() == 770);
        EvModelSender.resetAux();
        check("the first reading at once", EvModelSender.auxStep(230, 0) == 200);
        check("A/C at 23 C auto (770 W) waits for the hold", EvModelSender.auxStep(770, 5000) == 200
                && EvModelSender.auxStep(770, 5000 + EvModelSender.AUX_HOLD_MS) == 800);
        check("LO, fan 9 (1480 W) after the hold", EvModelSender.auxStep(1480, 70000) == 800
                && EvModelSender.auxStep(1480, 70000 + EvModelSender.AUX_HOLD_MS) == 1500);
        EvModelSender.resetAux();
        CanDb.set(CanDb.UNKNOWN);

        System.out.println(fail == 0 ? "CAN database generation: all ok" : "CAN database generation: FAILED");
        if (fail != 0) System.exit(1);
    }
}
