package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * Host test for ChargerAhead: a route source that only knows the next stop drives
 * PrecondCore through the same rules as Google Maps' route data (gpm-ev/test/run.sh,
 * hmgapi-mod/test/run.sh). Plain JVM.
 */
public final class ChargerAheadTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static final class Car implements PrecondCore.Vehicle {
        final List<String> writes = new ArrayList<String>();
        int indicator;

        public boolean compatible() {
            return true;
        }

        public int readEnabled() {
            return 2;
        }

        public int readReady() {
            return 1;
        }

        public int readIndicator() {
            return indicator;
        }

        public void write(int tx, int[] v) {
            StringBuilder s = new StringBuilder().append(tx);
            for (int x : v) s.append(' ').append(x);
            writes.add(s.toString());
        }

        public void pause(long ms) {
        }
    }

    static final class Journal implements PrecondCore.Journal {
        boolean owned;

        public boolean pending() {
            return owned;
        }

        public void set(boolean o) {
            owned = o;
        }
    }

    public static void main(String[] args) {
        Car car = new Car();
        Journal j = new Journal();
        PrecondCore core = new PrecondCore(car, j, new PrecondCore.Logger() {
            public void log(String m) {
                if (System.getenv("VERBOSE") != null) System.out.println("  EvPrecond: " + m);
            }
        });
        ChargerAhead ahead = new ChargerAhead(core);
        long t = 1000;
        core.recover(t);

        ahead.guiding(true, t);
        ahead.next("Main St", 0, 30000, 1500, t);
        core.tick(t += 5000);
        check("next stop not a charger: no target, nothing sent", core.state() == PrecondCore.ST_IDLE && car.writes.isEmpty());

        ahead.next("Electrify America Somewhere", 350, 80000, 4500, t);
        core.tick(t += 5000);
        check("a 350 kW charger 75 min away: waits (window 60 min)", core.state() == PrecondCore.ST_WAITING && car.writes.isEmpty());
        check("... and it is the target: " + core.chargerKw() + " kW", core.isCharger() && core.chargerKw() == 350);

        ahead.next("Electrify America Somewhere", 350, 60000, 3000, t);
        core.tick(t += 5000);
        check("50 min away: started, journal first: " + car.writes, core.state() == PrecondCore.ST_REQUESTED && j.owned
                && car.writes.toString().equals("[65 60, 66 50, 62 2 3]"));

        car.writes.clear();
        ahead.next("Electrify America Somewhere", 350, 58000, 2900, t);
        core.tick(t += 5000);
        check("maintained with the new distance and time: " + car.writes, car.writes.toString().equals("[65 58, 66 48]"));

        car.writes.clear();
        ahead.next("Electrify America Somewhere", 350, 150, 10, t);
        check("arrived (within 200 m): cancelled: " + car.writes, car.writes.toString().equals("[65 2047, 66 1023, 62 0 0]"));
        core.tick(t += 70000);
        check("... released after the confirm time", !j.owned && core.state() == PrecondCore.ST_DONE);

        // a slow charger is no target (precondition above 50 kW)
        PrecondCore c2 = new PrecondCore(new Car(), new Journal(), new PrecondCore.Logger() {
            public void log(String m) {
            }
        });
        ChargerAhead a2 = new ChargerAhead(c2);
        a2.guiding(true, t);
        a2.next("Library", 7, 10000, 600, t);
        check("a 7 kW AC charger isn't a target", c2.state() == PrecondCore.ST_IDLE && c2.chargerKw() == 7);

        // the route ends while a request is held
        Car car3 = new Car();
        Journal j3 = new Journal();
        PrecondCore c3 = new PrecondCore(car3, j3, new PrecondCore.Logger() {
            public void log(String m) {
            }
        });
        ChargerAhead a3 = new ChargerAhead(c3);
        a3.guiding(true, t);
        a3.next("Ionna", 400, 20000, 900, t);
        c3.tick(t += 5000);
        check("started for a 400 kW stop 15 min away", c3.state() == PrecondCore.ST_REQUESTED);
        car3.writes.clear();
        a3.next("Home", 0, 5000, 300, t);
        check("the next stop is no longer a charger: cancelled: " + car3.writes, car3.writes.toString().equals("[65 2047, 66 1023, 62 0 0]"));
        a3.next("Ionna 2", 350, 20000, 900, t);
        c3.tick(t += 70000);
        a3.guiding(false, t);
        c3.tick(t += 5000);
        check("guidance ended: nothing held", !j3.owned && c3.state() == PrecondCore.ST_IDLE);

        System.out.println("ChargerAheadTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
