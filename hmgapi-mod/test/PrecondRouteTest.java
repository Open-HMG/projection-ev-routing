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
 * getters, a relay that doesn't answer, and what must hold over time: the lease, the end of
 * a route, other stops with the last ones' distance. The clock is the test's own
 * (SystemClock's and Handler's shims). Reuses ModTest's settings and PrecondTest's route
 * messages. hmgapi-mod/test/run.sh runs it.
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

    /** Google's app: its files, and the notices it was made to show */
    static final class App extends android.content.ContextWrapper {
        static File files;
        static final List<String> toasts = new ArrayList<String>();

        App() {
            super(null);
        }

        @Override
        public File getFilesDir() {
            return files;
        }

        @Override
        public void sendBroadcast(android.content.Intent i) {
            toasts.add(i.getAction() + " " + i.extras.get("com.hkmc.intent.extra.TOAST_MESSAGE"));
        }

        /** as LearnedBackupTest.app: android.jar's constructor only throws */
        static void start(File dir) throws Exception {
            files = dir;
            java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            android.app.ActivityThread.app = (App) ((sun.misc.Unsafe) f.get(null)).allocateInstance(App.class);
        }
    }

    /** the relay service behind Relay's socket, and HMG-API behind that */
    static final class Unit implements Relay.Transport, PrecondLoop.Api, PrecondLoop.Store {
        final List<String> lines = new ArrayList<String>(), asked = new ArrayList<String>(), log = new ArrayList<String>();
        final Map<String, String> settings = new HashMap<String, String>();
        PrecondLoop loop;
        String journal, holder;
        int indicator, setting = 2;
        /** down: nobody answers; busy: the core's thread is waiting for HMG-API, so answers don't change */
        boolean down, busy;

        long now() {
            return SystemClock.elapsedRealtime();
        }

        void step() {
            if (!busy) {
                loop.step(now());
            }
        }

        void restart(String product) {
            loop = new PrecondLoop(this, this, null, "egmp-aa-ev", product, new PrecondCore.Logger() {
                @Override
                public void log(String msg) {
                    log.add(msg);
                }
            }, null);
            loop.begin(now());
        }

        @Override
        public String exchange(String request) throws Exception {
            if (down) {
                throw new java.io.IOException("connection refused");
            }
            lines.add(request);
            String a = loop.answer(request, now());
            step();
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
            m.put("hv.conditioning", String.valueOf(setting));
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

    /** what Precond has waiting when its time comes, and the relay's own steps */
    static void seconds(int n) {
        for (int i = 0; i < n; i++) {
            SystemClock.testMs += 1000;
            Handler.runDue();
            UNIT.step();
        }
    }

    /** n times 5 s */
    static void run(int n) {
        seconds(5 * n);
    }

    static void stops(Object... s) throws Throwable {
        nextTurn(PrecondTest.sMsg(s));
    }

    /** to the next stop; Maps names no other distance */
    static void distance(int meters, int seconds) throws Throwable {
        nextTurn(PrecondTest.pMsg(new int[][] {{meters, seconds}}));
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

    /** the lease, a route's end, and a healthy relay that is asked seldom */
    static void overTime() throws Throwable {
        set(true, true);
        car(IONIQ5);
        route();
        UNIT.asked();
        UNIT.lines();
        run(24);   // Maps says nothing for two minutes, as in a jam
        String s = UNIT.asked();
        check("no news from Maps: still heard, the request held: " + s, !s.contains("stop") && "egmp-aa-ev".equals(UNIT.holder));
        int n = UNIT.lines().split(" \\| ").length;
        check("... a line every 5 s: " + n, n == 24);

        UNIT.lines();
        call(STATUS, 2);
        check("a route ends, the session goes on: the getters know at once: " + Precond.stateName() + " " + Precond.source(),
                !Precond.navActive() && Precond.source().isEmpty() && Precond.chargerKw() == -1 && Precond.remainingMeters() == -1
                && Precond.state() != PrecondCore.ST_REQUESTED);
        seconds(1);
        check("... and 1 s later what the relay made of it: " + Precond.stateName(), Precond.state() == PrecondCore.ST_CANCELLING
                || Precond.state() == PrecondCore.ST_IDLE);
        seconds(40);
        check("... " + UNIT.asked(), Precond.state() == PrecondCore.ST_IDLE && !Precond.navActive());

        route();
        UNIT.busy = true;   // the relay's core waits for HMG-API
        call(STATUS, 2);
        for (int i = 0; i < 8; i++) {
            check("the relay is late with it: no route here", !Precond.navActive() && Precond.state() == PrecondCore.ST_IDLE);
            seconds(1);
        }
        UNIT.busy = false;
        seconds(2);
        check("... then its word again", !Precond.navActive() && UNIT.asked().endsWith("stop"));
        route();
        UNIT.down = true;
        call(STATUS, 2);
        check("... or not there at all", !Precond.navActive());
        UNIT.down = false;
        run(10);

        UNIT.lines();
        boolean down = false;
        for (int i = 0; i < 600000 / 70; i++) {
            SystemClock.testMs += 70;   // the Handler's thread is up to that late
            down |= Precond.state() == PrecondCore.ST_ERROR;
            Handler.runDue();
        }
        n = UNIT.lines().split(" \\| ").length;
        check("ten minutes with no route: asked every 30 s: " + n, n >= 19 && n <= 21);
        SystemClock.sleptMs += 3600 * 1000;
        check("... never relay_down, nor after an hour's sleep", !down && Precond.state() != PrecondCore.ST_ERROR);
        run(7);
        UNIT.down = true;
        run(16);
        check("... but when it is", Precond.state() == PrecondCore.ST_ERROR && Precond.waitCode().equals("relay_down"));
        UNIT.down = false;
        run(6);
        check("... back", Precond.state() == PrecondCore.ST_IDLE);
    }

    /** Maps names other stops, and the distance to the new next one only in the message after */
    static void otherStops() throws Throwable {
        car(IONIQ5);
        UNIT.indicator = 0;
        call(STATUS, 1);
        stops("C", PrecondTest.DC150);
        distance(30000, 1200);
        run(2);
        UNIT.indicator = 1;
        run(1);
        UNIT.asked();
        stops("coffee", null, "C", PrecondTest.DC150);
        distance(5000, 300);
        run(1);
        distance(40, 5);
        run(1);
        stops("C", PrecondTest.DC150);
        run(1);   // later than the car would have it
        distance(20000, 900);
        run(4);
        String s = UNIT.asked();
        check("at a stop before the charger, then on to it: goes on: " + s, !s.contains("stop") && s.endsWith("route 20 15")
                && Precond.state() == PrecondCore.ST_ACTIVE);
        stops("C", new int[] {40000, 150000, 900});
        run(1);
        s = UNIT.asked();
        check("the same stop with another planned energy keeps its distance: " + s, s.equals("route 20 15") && Precond.remainingMeters() == 20000);
        UNIT.indicator = 0;
        endRoute();
        run(4);
        UNIT.asked();

        int started = 0;
        for (int every = 1; every <= 6; every += 5) {
            for (int at = 0; at < 20; at++) {
                call(STATUS, 1);
                stops("home", null);
                distance(5000, 300);
                seconds(10 + at);
                stops("far", PrecondTest.DC150, "home", null);
                distance(300000, 10800);
                for (int i = 1; i < 30; i++) {
                    seconds(1);
                    if (i % every == 0) distance(300000 - 30 * i, 10800 - i);
                }
                started += UNIT.asked().contains("start") ? 1 : 0;
                check("too far: " + Precond.waitCode(), Precond.waitCode().equals("too_far"));
                call(STATUS, 2);
                seconds(3);
            }
        }
        check("a charger 300 km away added 5 km from home: never started: " + started, started == 0);

        call(STATUS, 1);
        stops("C", PrecondTest.DC150);
        distance(30000, 1200);
        stops("D", PrecondTest.DC150);
        run(3);
        check("no distance to a new stop: no start: " + Precond.waitCode(), UNIT.asked().isEmpty() && Precond.waitCode().equals("no_distance"));
        endRoute();
        call(STATUS, 1);
        distance(30000, 1200);
        stops("C", PrecondTest.DC150);
        run(3);
        check("the first stop may come after its distance", UNIT.asked().startsWith("auto-start 30 20"));
        endRoute();
        UNIT.asked();
    }

    /** a session whose end nobody told us of */
    static void sessions() throws Throwable {
        car(IONIQ5);
        route();
        UNIT.asked();
        UNIT.lines();
        Precond.onSessionStart(android.app.ActivityThread.app);
        String s = UNIT.lines(), h = UNIT.asked();
        check("a new session: the relay is told the last one is over: " + s + " / " + h, s.equals("bye | precond") && h.equals("stop")
                && !Precond.navActive());
        Precond.stop();
        check("... a session that said nothing has no end to tell", UNIT.lines().isEmpty());
    }

    /** the car's own setting is off: the driver is told, once a route */
    static void notice() throws Throwable {
        car(IONIQ5);
        UNIT.setting = 1;
        App.toasts.clear();
        route();
        run(10);
        check("one notice on the head unit's screen: " + App.toasts, App.toasts.toString().equals(
                "[com.hkmc.intent.action.TOAST " + PrecondCore.SETTING_OFF_NOTICE + "]"));
        check("... and nothing started: " + Precond.waitCode(), UNIT.asked().isEmpty() && Precond.waitCode().equals("setting_off:1"));
        UNIT.setting = 2;
        endRoute();
    }

    /** the mod is loaded in every app, and a saved setting is told to each: only Google's asks the relay */
    static void otherApps() throws Exception {
        java.lang.reflect.Field handler = Precond.class.getDeclaredField("sHandler");
        handler.setAccessible(true);
        Constructor<?> c = hmgapi.hook.LoadedApp.class.getDeclaredConstructor(String.class, String.class, ClassLoader.class, android.content.Context.class);
        c.setAccessible(true);
        hmgapi.hook.ModContext mod = HmgApiEntry.sMod;
        HmgApiEntry e = new HmgApiEntry();
        for (String app : new String[] {"com.android.settings", "com.tcc.iap2server", HmgApiEntry.GPM + ".other"}) {
            HmgApiEntry.sMod = null;   // as in a process appLoaded had nothing to do in
            e.appLoaded(mod, (hmgapi.hook.LoadedApp) c.newInstance(app, app, null, null));
            e.onSettingsChanged(mod);
            e.onEnabled(mod, false);
            check("a setting changed, in " + app + ": no thread, nobody asked: " + UNIT.lines, handler.get(null) == null && UNIT.lines().isEmpty());
        }
        HmgApiEntry.sMod = mod;
        HmgApiEntry.sInGpm = true;
        e.onSettingsChanged(mod);
        check("... in Google's app the relay is asked: " + UNIT.lines, handler.get(null) != null && UNIT.lines().equals("precond"));
        run(1);
        UNIT.lines();
    }

    public static void main(String[] a) throws Throwable {
        File dir = File.createTempFile("precond", "");
        dir.delete();
        dir.mkdirs();
        App.start(dir);
        SystemClock.testMs = 1000000;
        File old = new File(dir, "evprecond.owned");
        check("(beta 2's journal is there)", old.createNewFile());
        Relay.sTransport = UNIT;
        car(IONIQ5);
        set(false, true);
        check("nothing asked yet: off", Precond.state() == PrecondCore.ST_OFF && Precond.source().isEmpty());

        otherApps();
        Precond.watch();
        check("GPM's process starts: the status is asked for: " + UNIT.lines, UNIT.lines().equals("precond"));
        check("beta 2's journal is gone", !old.exists());

        quiet("preconditioning off, learning on");
        String s = UNIT.lines();
        check("the lines: a change at once, the first distances too, then the heartbeat: " + s,
                s.equals("facts 1 - - | facts 1 1 - | facts 1 1 30000:1200 | facts 1 1 30000:1200 | facts 1 1 30000:1200 | facts 1 1 30000:1200"));
        nextTurn(PrecondTest.pMsg(new int[][] {{29950, 1198}}));
        UNIT.lines();
        nextTurn(PrecondTest.pMsg(new int[][] {{29900, 1195}}));
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));
        s = UNIT.lines();
        check("distances within 2 s of a line and the same stop again wait: " + s, s.isEmpty());
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150, "home", null}));
        s = UNIT.lines();
        check("another stop doesn't, and has no distance yet: " + s, s.equals("facts 1 2 -"));
        distance(29900, 1195);
        s = UNIT.lines();
        check("... its first one goes out at once: " + s, s.equals("facts 1 2 29900:1195"));
        nextTurn(PrecondTest.sMsg(new Object[] {"C", PrecondTest.DC150}));
        distance(30000, 1200);
        UNIT.lines();
        for (int i = 1; i <= 10; i++) {
            seconds(1);
            distance(30000 - i, 1200);
        }
        s = UNIT.lines();
        check("a distance each second: a line every other: " + s, s.split(" \\| ").length >= 5 && s.split(" \\| ").length <= 6);
        distance(30000, 1200);

        // the same route, once the owner turns it on (which HMG-API then has no saved value for, or "true")
        set(true, true);
        UNIT.settings.clear();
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
        UNIT.exchange("facts 1 cp 9 1 1 1 " + UNIT.now() + " 1:350:48000:1200:7 12000:600");
        UNIT.lines();
        seconds(1);
        check("a CarPlay route in the getters: " + Precond.source() + " " + Precond.chargerKw(), Precond.source().equals("cp")
                && Precond.chargerKw() == 350 && Precond.chargerDepartureWh() == 48000 && Precond.chargerChargeSeconds() == 1200
                && Precond.remainingMeters() == 12000 && UNIT.lines().equals("precond"));
        Precond.stop();
        check("... which the end of an Android Auto session leaves alone", Precond.source().equals("cp"));
        seconds(1);
        UNIT.lines();
        run(4);
        check("... asked for every 5 s", UNIT.lines().equals("precond | precond | precond | precond"));
        UNIT.exchange("bye cp 9");
        run(1);
        check("... until it ends", Precond.source().isEmpty() && Precond.chargerKw() == -1);

        // the relay doesn't answer
        route();
        check("(guiding)", Precond.navActive());
        UNIT.down = true;
        run(1);
        check("one answer missing: the last one stands", Precond.navActive() && Precond.waitCode().isEmpty());
        run(4);
        check("... for 25 s", Precond.navActive());
        run(2);
        check("none for 30 s: an error, relay_down, no route", Precond.state() == PrecondCore.ST_ERROR && Precond.waitCode().equals("relay_down")
                && !Precond.navActive() && Precond.chargerKw() == -1 && Precond.source().isEmpty());
        UNIT.down = false;
        run(2);   // the first answer is from before that line, when the relay had given us up
        check("... back", Precond.navActive() && Precond.chargerKw() == 150);
        set(false, false);
        Precond.stop();
        run(20);
        Precond.Status off = Precond.sStatus;
        check("everything off: nobody asks, and that isn't an error", !off.asking && Precond.state() == PrecondCore.ST_OFF);

        check("not a status line", Precond.Status.parse("ok", 0) == null && Precond.Status.parse("err unknown request", 0) == null
                && Precond.Status.parse(null, 0) == null && Precond.Status.parse("ok 2 aa 3 - 1 1 1 1 1 1 1 0", 0) == null
                && Precond.Status.parse("ok 1 aa x - 1 1 1 1 1 1 1 0", 0) == null);
        Precond.Status n = Precond.Status.parse("ok 1 aa 2 setting_off:1 1 - 1200 1 150 - - 1", 0);
        check("a notice, a wait code, an unknown number", n.notice && n.wait.equals("setting_off:1") && n.meters == -1 && n.seconds == 1200);
        overTime();
        otherStops();
        sessions();
        notice();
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
