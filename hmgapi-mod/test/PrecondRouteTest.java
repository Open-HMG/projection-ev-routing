package com.google.android.projection.protocol;

import android.os.Handler;
import android.os.SystemProperties;

import java.io.File;
import java.lang.reflect.Constructor;

import hmgapi.hook.MethodHook;

/**
 * Maps' route data from the mod's two navigation hooks through Precond itself, as the car
 * runs it (its own core, switch and relay calls; only the car's readings are faked, and they
 * would let a start through). With "preconditioning" off, or on an EV it isn't for, the
 * charger is known to the learning and nothing at all is asked of the relay service. The
 * same route with it on does start, so the quiet is the switch's doing. And HmgVehicle on
 * its own refuses a start then, but never a stop. Reuses ModTest's fakes and PrecondTest's
 * route messages. hmgapi-mod/test/run.sh runs it.
 */
public final class PrecondRouteTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static final MethodHook NEXT_TURN = HmgApiEntry.nextTurnHook(), STATUS = HmgApiEntry.navStatusHook();
    static final String IONIQ5 = "NEEV23.USA.0000.V016.010.260903", KONA = "OSPEEV.USA.0000.V016.010.260903";

    /** a hooked method's call, as HMG-API hands it to the mod's hook */
    static void call(MethodHook h, Object... args) throws Throwable {
        Constructor<?> c = MethodHook.Param.class.getDeclaredConstructor(
                java.lang.reflect.Member.class, Object.class, Object[].class);
        c.setAccessible(true);
        java.lang.reflect.Method m = MethodHook.class.getDeclaredMethod("beforeHookedMethod", MethodHook.Param.class);
        m.setAccessible(true);
        m.invoke(h, c.newInstance(null, null, args));
    }

    static void nextTurn(String line) throws Throwable {
        call(NEXT_TURN, line, 0, HmgApiEntry.EV_NAV_DUMP, null, 0, 0);
    }

    /** Maps guides to a 150 kW charger 30 km / 20 min away, and three refreshes pass */
    static void route() throws Throwable {
        call(STATUS, 1);
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));
        nextTurn(PrecondTest.pMsg(new int[][] {{30000, 1200}}));
        for (int i = 0; i < 3; i++) {
            Handler.runDelayed();
        }
    }

    static void endRoute() throws Throwable {
        call(STATUS, 2);
        Handler.runDelayed();
        Handler.runDelayed();
    }

    /** what the relay was asked to do; the journal's own lines and the "are you there" aren't requests to the car */
    static String asked(ModTest.FakeRelay relay) {
        StringBuilder s = new StringBuilder();
        for (String r : relay.requests) {
            if (!r.startsWith("journal") && !r.equals("ping")) {
                s.append(s.length() == 0 ? "" : " | ").append(r);
            }
        }
        relay.requests.clear();
        return s.toString();
    }

    static void car(String product, boolean preconditioning, boolean learning) throws Exception {
        SystemProperties.props.put("ro.build.product", product);
        ModTest.settings("preconditioning", preconditioning, "model_learning", learning);
    }

    static void quiet(String what, ModTest.FakeRelay relay) throws Throwable {
        route();
        check(what + ": the hooks hand the route on", Precond.navActive() && Precond.chargerKw() == 150
                && Precond.remainingMeters() == 30000);
        String s = asked(relay);
        check(what + ": nothing asked of the car: " + s, s.isEmpty());
        check(what + ": the route is Android Auto's", "aa".equals(Precond.source()));
        check(what + ": the state is off: " + Precond.stateName(), Precond.state() == PrecondCore.ST_OFF);
    }

    static void refused(String what, ModTest.FakeRelay relay) throws Exception {
        Precond.HmgVehicle v = new Precond.HmgVehicle();
        v.write(PrecondCore.TX_ROUTE_KM, new int[] {30});
        v.write(PrecondCore.TX_REMAIN_MIN, new int[] {20});
        boolean threw = false;
        try {
            v.write(PrecondCore.TX_STATION, new int[] {2, 3});
        } catch (IllegalStateException e) {
            threw = true;
        }
        check(what + ": a start isn't sent, even if asked for", threw && asked(relay).isEmpty());
        v.write(PrecondCore.TX_STATION, new int[] {0, 0});
        String s = asked(relay);
        check(what + ": a stop is: " + s, s.equals("stop"));
    }

    public static void main(String[] a) throws Throwable {
        File dir = File.createTempFile("precond", "");
        dir.delete();
        dir.mkdirs();
        LearnedBackupTest.app(dir);
        ModTest.FakeRelay relay = new ModTest.FakeRelay();
        Relay.sTransport = relay;
        ModTest.Car car = new ModTest.Car();   // READY, the car's own setting on, not conditioning
        Precond.sVehicle = car;

        car(IONIQ5, false, true);
        quiet("preconditioning off, learning on", relay);
        refused("preconditioning off", relay);

        // the same route, once the owner turns it on
        car(IONIQ5, true, true);
        Precond.check();
        String s = asked(relay);
        check("turned on with that route set: starts: " + s, s.equals("start 30 20"));
        car.indicator = 1;
        car(IONIQ5, false, true);
        Precond.check();
        s = asked(relay);
        check("turned off again: stopped at once: " + s, s.equals("stop"));
        car.indicator = 0;
        Handler.runDelayed();
        quiet("... and not started again", relay);
        endRoute();

        car(KONA, true, true);
        quiet("the setting on, not an E-GMP car", relay);
        refused("not an E-GMP car", relay);
        endRoute();
        check("route ended: no charger", !Precond.navActive() && Precond.chargerKw() == -1 && "".equals(Precond.source()));

        car(IONIQ5, false, false);
        route();
        check("preconditioning and learning off: the route isn't read", !Precond.navActive() && Precond.chargerKw() == -1);
        check("... and nothing asked of the car", asked(relay).isEmpty());

        car(IONIQ5, true, false);
        route();
        s = asked(relay);
        check("preconditioning on, learning off: starts: " + s, s.equals("start 30 20"));
        Precond.stop();
        s = asked(relay);
        check("session end: stopped: " + s, s.equals("stop"));

        File[] left = dir.listFiles();
        for (File f : left == null ? new File[0] : left) {
            f.delete();
        }
        dir.delete();
        System.out.println("PrecondRouteTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
