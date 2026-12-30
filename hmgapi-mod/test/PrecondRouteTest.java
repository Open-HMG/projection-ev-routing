package com.google.android.projection.protocol;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;

import java.io.File;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import hmgapi.hook.MethodHook;

/**
 * Maps' route data from the mod's two navigation hooks to HMG-API, as the car runs it: the
 * hooks, Precond in Google's app, its lines over the socket (here a call), and the relay
 * service's own PrecondLoop; only HMG-API's answers are faked, and they would let a start
 * through. With "preconditioning" off, or on an EV it isn't for, the charger is known to
 * the learning and nothing at all is asked of HMG-API; the same route with it on starts, so
 * the quiet is the setting's doing. Then what Precond sends and when, a CarPlay route in its
 * getters, and a relay that doesn't answer. Reuses ModTest's settings and PrecondTest's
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

    /** the relay service behind Relay's socket, and HMG-API behind that */
    static final class Unit implements Relay.Transport, PrecondLoop.Api, PrecondLoop.Store {
        final List<String> lines = new ArrayList<String>(), asked = new ArrayList<String>(), log = new ArrayList<String>();
        final Map<String, String> settings = new HashMap<String, String>();
        PrecondLoop loop;
        String journal, holder;
        int indicator;
        boolean down;
        long now = SystemClock.elapsedRealtime();

        void restart(String product) {
            loop = new PrecondLoop(this, this, null, "egmp-aa-ev", product, new PrecondCore.Logger() {
                @Override
                public void log(String msg) {
                    log.add(msg);
                }
            }, null);
            loop.begin(now);
        }

        @Override
        public String exchange(String request) throws Exception {
            if (down) {
                throw new java.io.IOException("connection refused");
            }
            lines.add(request);
            String a = loop.answer(request, now);
            loop.step(now);
            return a;
        }

        @Override
        public String command(String name, String... args) throws Exception {
            String a = String.join(" ", args);
            if (a.equals("status")) {
                return holder == null ? "ok off" : "ok waiting (" + holder + ")";
            }
            asked.add(a);
            holder = a.equals("stop") ? null : "egmp-aa-ev";
            return "ok";
        }

        @Override
        public Map<String, String> vehicle(String... names) {
            Map<String, String> m = new HashMap<String, String>();
            m.put("hv.ready", "1");
            m.put("hv.conditioning", "2");
            m.put("hv.conditioning_active", String.valueOf(indicator));
            return m;
        }

        @Override
        public Map<String, String> settings() {
            return new HashMap<String, String>(settings);
        }

        @Override
        public String get() {
            return journal;
        }

        @Override
        public void put(String line) {
            journal = line;
        }

        /** what HMG-API was asked to do since the last call */
        String asked() {
            String s = String.join(" | ", asked);
            asked.clear();
            return s;
        }

        /** the lines since the last call, by their first word (facts with the guidance and the stops) */
        String lines() {
            StringBuilder b = new StringBuilder();
            for (String l : lines) {
                String[] w = l.split(" ");
                b.append(b.length() == 0 ? "" : " | ").append(w[0]);
                if (w[0].equals("facts")) {
                    b.append(' ').append(w[6]).append(' ').append(w[8].equals("-") ? "-" : w[8].split(",").length).append(' ').append(w[9]);
                }
            }
            lines.clear();
            return b.toString();
        }
    }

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

    static final Unit UNIT = new Unit();

    /** n times 5 s: what Precond had waiting, and the relay's own step */
    static void run(int n) {
        for (int i = 0; i < n; i++) {
            UNIT.now += 5000;
            Handler.runDelayed();
            UNIT.loop.step(UNIT.now);
        }
    }

    /** Maps guides to a 150 kW charger 30 km / 20 min away, and three refreshes pass */
    static void route() throws Throwable {
        call(STATUS, 1);
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));
        nextTurn(PrecondTest.pMsg(new int[][] {{30000, 1200}}));
        run(3);
    }

    static void endRoute() throws Throwable {
        call(STATUS, 2);
        run(2);
    }

    static void set(boolean preconditioning, boolean learning) throws Exception {
        ModTest.settings("preconditioning", preconditioning, "model_learning", learning);
        UNIT.settings.put("preconditioning", String.valueOf(preconditioning));
    }

    static void car(String product) {
        SystemProperties.props.put("ro.build.product", product);
        UNIT.restart(product);
    }

    static void quiet(String what) throws Throwable {
        route();
        check(what + ": the hooks hand the route on", Precond.navActive() && Precond.chargerKw() == 150
                && Precond.remainingMeters() == 30000 && Precond.remainingSeconds() == 1200 && Precond.isCharger());
        String s = UNIT.asked();
        check(what + ": nothing asked of HMG-API: " + s, s.isEmpty());
        check(what + ": the route is Android Auto's", "aa".equals(Precond.source()));
        check(what + ": the state is off: " + Precond.stateName(), Precond.state() == PrecondCore.ST_OFF);
    }

    public static void main(String[] a) throws Throwable {
        File dir = File.createTempFile("precond", "");
        dir.delete();
        dir.mkdirs();
        LearnedBackupTest.app(dir);
        File old = new File(dir, "evprecond.owned");
        check("(beta 2's journal is there)", old.createNewFile());
        Relay.sTransport = UNIT;
        car(IONIQ5);
        set(false, true);
        check("nothing asked yet: off", Precond.state() == PrecondCore.ST_OFF && Precond.source().isEmpty());

        Precond.watch();
        check("GPM's process starts: the status is asked for: " + UNIT.lines, UNIT.lines().equals("precond"));
        check("beta 2's journal is gone", !old.exists());

        quiet("preconditioning off, learning on");
        String s = UNIT.lines();
        check("the lines: a change at once, the first distances too, then the heartbeat: " + s,
                s.equals("facts 1 - - | facts 1 1 - | facts 1 1 30000:1200 | facts 1 1 30000:1200 | facts 1 1 30000:1200 | facts 1 1 30000:1200"));
        nextTurn(PrecondTest.pMsg(new int[][] {{29900, 1195}}));
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));
        s = UNIT.lines();
        check("distances within 2 s of a line and the same stop again wait: " + s, s.isEmpty());
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150, "home", null}));
        s = UNIT.lines();
        check("another stop doesn't: " + s, s.equals("facts 1 2 29900:1195"));
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));

        // the same route, once the owner turns it on
        set(true, true);
        Precond.check();
        run(3);
        s = UNIT.asked();
        check("turned on with that route set: starts: " + s, s.startsWith("auto-start 30 20"));
        UNIT.indicator = 1;
        run(1);
        UNIT.asked();
        check("the getters follow: " + Precond.stateName(), Precond.state() == PrecondCore.ST_REQUESTED || Precond.state() == PrecondCore.ST_ACTIVE);
        set(false, true);
        Precond.check();
        run(3);
        s = UNIT.asked();
        check("turned off again: stopped: " + s, s.endsWith("stop") && !s.contains("start"));
        UNIT.indicator = 0;
        run(2);
        endRoute();
        check("route ended: no charger", !Precond.navActive() && Precond.chargerKw() == -1 && "".equals(Precond.source()));
        quiet("... and the next route isn't started");
        endRoute();

        car(KONA);
        set(true, true);
        quiet("the setting on, not an E-GMP car");
        endRoute();

        car(IONIQ5);
        set(false, false);
        route();
        check("preconditioning and learning off: the route isn't read", !Precond.navActive() && Precond.chargerKw() == -1);
        check("... and nothing asked of HMG-API", UNIT.asked().isEmpty());

        set(true, false);
        Precond.check();
        route();
        s = UNIT.asked();
        check("preconditioning on, learning off: starts: " + s, s.startsWith("auto-start 30 20"));
        UNIT.lines();
        Precond.stop();
        s = UNIT.asked();
        check("session end: stopped: " + s, s.equals("stop"));
        check("... said with bye: ", UNIT.lines().equals("bye") && !Precond.navActive() && Precond.state() == PrecondCore.ST_IDLE);
        Precond.stop();
        check("... once", UNIT.lines().isEmpty());

        // an iPhone's route, with no Android Auto: the log and the learners see it
        UNIT.exchange("facts 1 cp 9 1 1 1 " + UNIT.now + " 1:350:48000:1200:7 12000:600");
        UNIT.lines();
        run(1);
        check("a CarPlay route in the getters: " + Precond.source() + " " + Precond.chargerKw(), Precond.source().equals("cp")
                && Precond.chargerKw() == 350 && Precond.chargerDepartureWh() == 48000 && Precond.chargerChargeSeconds() == 1200
                && Precond.remainingMeters() == 12000 && UNIT.lines().equals("precond"));
        Precond.stop();
        check("... which the end of an Android Auto session leaves alone", Precond.source().equals("cp"));
        UNIT.exchange("bye cp 9");
        run(1);
        check("... until it ends", Precond.source().isEmpty() && Precond.chargerKw() == -1);

        // the relay doesn't answer
        route();
        check("(guiding)", Precond.navActive());
        UNIT.down = true;
        run(1);
        check("one answer missing: the last one stands", Precond.navActive() && Precond.waitCode().isEmpty());
        Precond.sStatus = Precond.Status.parse("ok 1 aa 3 - 1 30000 1200 1 150 - - 0", SystemClock.elapsedRealtime() - Precond.STATUS_MS - 1000);
        check("none for 30 s: an error, relay_down, no route", Precond.state() == PrecondCore.ST_ERROR && Precond.waitCode().equals("relay_down")
                && !Precond.navActive() && Precond.chargerKw() == -1 && Precond.source().isEmpty());
        UNIT.down = false;
        run(1);
        check("... back", Precond.navActive() && Precond.chargerKw() == 150);
        set(false, false);
        Precond.stop();
        Handler.runDelayed();
        Precond.Status off = Precond.sStatus;
        check("everything off: nobody asks, and that isn't an error", !off.asking && Precond.state() == PrecondCore.ST_OFF);

        check("not a status line", Precond.Status.parse("ok", 0) == null && Precond.Status.parse("err unknown request", 0) == null
                && Precond.Status.parse(null, 0) == null && Precond.Status.parse("ok 2 aa 3 - 1 1 1 1 1 1 1 0", 0) == null
                && Precond.Status.parse("ok 1 aa x - 1 1 1 1 1 1 1 0", 0) == null);
        Precond.Status n = Precond.Status.parse("ok 1 aa 2 setting_off:1 1 - 1200 1 150 - - 1", 0);
        check("a notice, a wait code, an unknown number", n.notice && n.wait.equals("setting_off:1") && n.meters == -1 && n.seconds == 1200);
        for (String l : UNIT.log) {
            check("no session or stop named in the log: " + l, !l.matches(".*[0-9]{9}.*"));
        }

        File[] left = dir.listFiles();
        for (File f : left == null ? new File[0] : left) {
            f.delete();
        }
        dir.delete();
        System.out.println("PrecondRouteTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
