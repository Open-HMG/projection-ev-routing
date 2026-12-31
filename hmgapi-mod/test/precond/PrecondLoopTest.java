package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The pieces of the relay service's preconditioning on their own (hmgapi-mod/test/run.sh);
 * PrecondSim runs them together:
 *  - PrecondFacts: the line both ways, and what isn't one;
 *  - PrecondLoop: the queue when the core's thread is held up, its thread, and its end;
 *  - RelayVehicle: the commands for PrecondCore's profile, HMG-API's refusals, whose
 *    request is stopped.
 */
public final class PrecondLoopTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    /** HMG-API: answers what it's told to, in turn, and "ok ..." after that */
    static class Api implements PrecondLoop.Api {
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        /** what the owner saved: nothing, as on a new install */
        final Map<String, String> settings = new HashMap<String, String>();
        String status = "ok off", answer = "ok";
        volatile CountDownLatch hold;

        @Override
        public String command(String name, String... args) throws Exception {
            String a = String.join(" ", args);
            asked.add(a);
            String r = a.equals("status") ? status : answer;
            if (!r.startsWith("ok")) {
                throw new Exception(r);
            }
            return r;
        }

        @Override
        public Map<String, String> vehicle(String... names) throws Exception {
            CountDownLatch h = hold;
            if (h != null) {
                h.await();
            }
            Map<String, String> m = new HashMap<String, String>();
            m.put("hv.ready", "1");
            m.put("hv.conditioning", "2");
            m.put("hv.conditioning_active", "0");
            return m;
        }

        @Override
        public Map<String, String> settings() throws Exception {
            CountDownLatch h = hold;
            if (h != null) {
                h.await();
            }
            return new HashMap<String, String>(settings);
        }

        String drain() {
            String s = String.join(" | ", asked);
            asked.clear();
            return s;
        }
    }

    static final class Mem implements PrecondLoop.Store {
        volatile String line;

        @Override
        public String get() {
            if ("broken".equals(line)) {
                throw new StackOverflowError("simulated");
            }
            return line;
        }

        @Override
        public void put(String l) {
            line = l;
        }
    }

    static final PrecondCore.Logger QUIET = new PrecondCore.Logger() {
        @Override
        public void log(String msg) {
            if (System.getenv("VERBOSE") != null) System.out.println("    " + msg);
        }
    };

    static PrecondLoop loop(Api api, Mem mem, Runnable exit) {
        return new PrecondLoop(api, mem, null, "egmp-aa-ev", "CVEV.USA.0000.V015.012.260507", QUIET, exit);
    }

    // ---- the line

    static boolean refused(String line) {
        try {
            PrecondFacts.parse(line);
            return false;
        } catch (IllegalArgumentException e) {
            return !String.valueOf(e.getMessage()).contains("77777") || line == null;   // nor is the line in the message
        }
    }

    static void testFacts() {
        String line = "facts 1 cp 18446744073709551615 12 3 1 123456 1:350:48000:1200:5a00beef,0:-:-:-:0,1:50:-:-:ffffffff 32000:1600,-:-,90000:-";
        PrecondFacts f = PrecondFacts.parse(line);
        check("a line and back", f.line().equals(line));
        check("its fields", f.src.equals("cp") && f.seq == 12 && f.rt == 3 && f.guide == 1 && f.t == 123456
                && f.stops.size() == 3 && f.stops.get(0).maxPowerKw == 350 && f.stops.get(0).departureWh == 48000
                && f.stops.get(0).chargeSeconds == 1200 && !f.stops.get(1).hasStation && f.stops.get(1).maxPowerKw == -1
                && f.stops.get(2).key == -1 && f.stops.get(2).index == 2 && f.rems.get(1).meters == -1 && f.rems.get(2).seconds == -1);
        check("no stops, no distances", PrecondFacts.parse("facts 1 aa 7 1 0 0 0 - -").line().equals("facts 1 aa 7 1 0 0 0 - -"));
        String ok = "facts 1 aa 77777 1 1 1 1 1:1:1:1:1 1:1";
        check("the pattern the bad ones break", !refused(ok));
        StringBuilder many = new StringBuilder("1:1:1:1:1");
        for (int i = 0; i < 12; i++) many.append(",1:1:1:1:1");
        StringBuilder longer = new StringBuilder("facts 1 aa 77777 1 1 1 1 - ");
        while (longer.length() < 910) longer.append("1:1,");
        String[] bad = {null, "", "facts", "facts 2 aa 77777 1 1 1 1 - -", "facts 1 xx 77777 1 1 1 1 - -", "facts 1 aa -77777 1 1 1 1 - -",
                "facts 1 aa 7777f 1 1 1 1 - -", "facts 1 aa 777777777777777777777 1 1 1 1 - -", "facts 1 aa 77777 -1 1 1 1 - -",
                "facts 1 aa 77777 1 1 3 1 - -", "facts 1 aa 77777 1 1 1 1 -", "facts 1 aa 77777 1 1 1 1 - - -", "facts 1 aa 77777 1 1 1 1  - -",
                "facts 1 aa 77777 1 1 1 1 2:1:1:1:1 -", "facts 1 aa 77777 1 1 1 1 1:1:1:1 -", "facts 1 aa 77777 1 1 1 1 1:1:1:1:1, -",
                "facts 1 aa 77777 1 1 1 1 1:1:1:1:123456789 -", "facts 1 aa 77777 1 1 1 1 1:9999999999:1:1:1 -",
                "facts 1 aa 77777 1 1 1 1 - 1", "facts 1 aa 77777 1 1 1 1 - 1:1:1", "facts 1 aa 77777 1 1 1 1 - 1:1;rm",
                "facts 1 aa 77777 1 1 1 1 Main:1:1:1:1 -", "facts 1 aa 77777 1 1 1 1 " + many + " -", longer.toString(),
                "facts 1 aa 77777 9999999999999999999 1 1 1 - -", "facts 1 aa 77777 1 1 1 1 - -\n"};
        for (String b : bad) {
            check("refused: " + b, refused(b));
        }
        PrecondFacts big = new PrecondFacts();
        big.src = "cp";
        big.sid = "18446744073709551615";
        big.seq = Long.MAX_VALUE;
        big.rt = Integer.MAX_VALUE;
        big.t = Long.MAX_VALUE;
        for (int i = 0; i < 12; i++) {
            big.stops.add(new NavProto.Destination(i, true, 100000, 86400, 1000, -1));
            big.rems.add(new NavProto.Remaining(9999999, 999999));
        }
        check("twelve stops fit in a line: " + big.line().length(), PrecondFacts.parse(big.line()).stops.size() == 12);

        AaFeed trip = new AaFeed(new Random(4));
        List<NavProto.Destination> long14 = new ArrayList<NavProto.Destination>();
        for (int i = 0; i < 14; i++) {
            long14.add(new NavProto.Destination(i, true, -1, -1, 150, 0x1000 + i));
        }
        trip.onNavStatus(1, 5);
        trip.onDestinations(long14, 5);
        check("a trip with more stops than that: the first twelve", PrecondFacts.parse(trip.line()).stops.size() == 12);

        AaFeed a = new AaFeed(new Random(5)), b = new AaFeed(new Random(6));
        List<NavProto.Destination> one = Collections.singletonList(new NavProto.Destination(0, true, -1, -1, 150, 0x1234));
        for (AaFeed x : new AaFeed[] {a, b}) {
            x.onNavStatus(1, 5);
            check("a new stop is a change, the same isn't", x.onDestinations(one, 6) && !x.onDestinations(one, 7)
                    && !x.onDestinations(Collections.<NavProto.Destination>emptyList(), 8));
        }
        PrecondFacts fa = PrecondFacts.parse(a.line()), fb = PrecondFacts.parse(b.line());
        check("each session has its own id and its own keys, and time is the last news'", !fa.sid.equals(fb.sid)
                && fa.stops.get(0).key != fb.stops.get(0).key && fa.stops.get(0).key != 0x1234 && fa.t == 7);
        check("a new route when guidance begins, not when it reroutes", a.onNavStatus(3, 9) && PrecondFacts.parse(a.line()).rt == 1
                && a.onNavStatus(2, 10) && PrecondFacts.parse(a.line()).stops.isEmpty() && a.onNavStatus(1, 11)
                && PrecondFacts.parse(a.line()).rt == 2);
    }

    // ---- the loop

    static String facts(int seq, int rt, int guide) {
        return "facts 1 aa 5 " + seq + " " + rt + " " + guide + " 1000 1:150:-:-:7 30000:1500";
    }

    static void testQueue() {
        Api api = new Api();
        PrecondLoop l = loop(api, new Mem(), null);
        l.begin(0);
        int seq = 0;
        l.answer(facts(++seq, 1, 1), 0);
        l.answer(facts(++seq, 1, 0), 0);
        l.answer("bye cp 9", 0);
        for (int i = 0; i < 500; i++) {
            l.answer(facts(++seq, 2, 1), 0);
        }
        check("the queue stays at its limit: " + l.queued(), l.queued() == PrecondLoop.QUEUE_MAX);
        l.answer(facts(++seq, 2, 0), 0);
        l.answer(facts(++seq, 3, 1), 0);
        l.step(0);
        l.step(5000);
        check("... and the last route is known: " + api.asked, api.drain().equals("status | auto-start 30 25")
                && l.answer("precond", 0).startsWith("ok 1 aa 3 "));
        for (int i = 0; i < 200; i++) {
            l.answer(facts(++seq, 10 + i, i % 2), 0);
        }
        check("changes only: still at its limit", l.queued() == PrecondLoop.QUEUE_MAX);

        check("bad ones are answered, not queued", l.answer("facts 1 aa", 0).equals("err bad facts") && l.answer("facts", 0).equals("err bad facts")
                && l.answer("bye aa", 0).equals("err bad bye") && l.answer("bye aa x", 0).equals("err bad bye")
                && l.answer("bye", 0).equals("err bad bye") && l.queued() == PrecondLoop.QUEUE_MAX);
        check("others are for the service", l.answer("ping", 0) == null && l.answer("factsheet", 0) == null && l.answer("start 30 20", 0) == null);
        check("held", PrecondLoop.held("1") && PrecondLoop.held("1 1 5 2") && !PrecondLoop.held("0 1 5 2") && !PrecondLoop.held(null));
        List<PrecondLoop.Past> r = PrecondLoop.routes("1 1 5 2:2:4294967295;2 99 1:-:-;1 5 1:3:-;1 5 9");
        check("the routes a journal names", r.size() == 4 && r.get(0).route.equals("1 5 2") && r.get(0).starts == 2 && r.get(0).done == -1
                && r.get(1).route.equals("2 99 1") && r.get(1).starts == -1 && r.get(1).done == null
                && r.get(2).starts == 3 && r.get(2).done == null && r.get(3).route.equals("1 5 9") && r.get(3).starts == -1
                && PrecondLoop.routes("1").isEmpty() && PrecondLoop.routes("1 x;3 5 1:1:-;1 5 1:1:").isEmpty() && PrecondLoop.routes(null).isEmpty());

        // Google's app says goodbye, and the iPhone's half talks on while HMG-API is slow
        api = new Api();
        l = loop(api, new Mem(), null);
        l.begin(0);
        l.answer(facts(1, 1, 1), 0);
        l.step(0);
        l.step(5000);
        api.drain();
        api.status = "ok waiting (egmp-aa-ev)";
        l.answer("bye aa 5", 5000);
        for (int i = 1; i <= 100; i++) {
            l.answer("facts 1 cp 9 " + i + " 1 1 1000 0:-:-:-:7 9000:500", 5000);
        }
        l.step(5000);
        check("a full queue drops repeats, not a goodbye: " + api.asked, api.drain().equals("status | stop")
                && l.answer("precond", 5000).startsWith("ok 1 cp "));
    }

    /** who is told that the car's own setting is off */
    static void testNotice() {
        Api api = new Api() {
            @Override
            public Map<String, String> vehicle(String... names) throws Exception {
                Map<String, String> m = super.vehicle(names);
                m.put("hv.conditioning", "1");
                return m;
            }
        };
        PrecondLoop l = loop(api, new Mem(), null);
        l.begin(0);
        String cp = "facts 1 cp 9 %d 1 1 1000 0:-:-:-:7 9000:500";
        l.answer(facts(1, 1, 1), 0);
        l.answer(String.format(cp, 1), 0);
        l.step(0);
        l.step(5000);
        check("the notice isn't for the other phone, nor for who only asks", l.answer(String.format(cp, 2), 5000).endsWith(" 0")
                && l.answer("precond", 5000).endsWith(" 0"));
        check("... but for the one whose route it is, once", l.answer(facts(2, 1, 1), 5000).endsWith(" 1")
                && l.answer(facts(3, 1, 1), 5000).endsWith(" 0"));
    }

    // ---- the settings

    /** what a route to a fast charger makes the relay ask HMG-API for, with these settings saved (key, value, ...) */
    static String sent(String src, String... saved) {
        Api api = new Api();
        for (int i = 0; i < saved.length; i += 2) {
            api.settings.put(saved[i], saved[i + 1]);
        }
        PrecondLoop l = loop(api, new Mem(), null);
        l.begin(0);
        l.answer("facts 1 " + src + " 5 1 1 1 1000 1:150:-:-:7 32000:1600", 1000);
        l.step(1000);
        l.step(6000);
        return api.drain();
    }

    /** HMG-API hands over what was saved, without the defaults: they are settings.json's here too */
    static void testSettings() throws Exception {
        String start = "status | auto-start 32 27";
        check("nothing ever saved: Android Auto starts", sent("aa").equals(start));
        check("... the iPhone doesn't", sent("cp").isEmpty());
        check("only another setting saved: the same", sent("aa", "ev_log", "false").equals(start) && sent("cp", "ev_log", "false").isEmpty());
        check("turned off: nobody", sent("aa", "preconditioning", "false").isEmpty()
                && sent("cp", "preconditioning", "false", "precond_carplay", "on").isEmpty());
        check("the iPhone's on, the other never saved: both", sent("cp", "precond_carplay", "on").equals(start)
                && sent("aa", "precond_carplay", "on").equals(start));
        check("watch only, or anything else: not the iPhone", sent("cp", "precond_carplay", "watch").isEmpty()
                && sent("cp", "precond_carplay", "true").isEmpty() && sent("aa", "precond_carplay", "watch").equals(start));
        check("a threshold alone", sent("aa", "precond_min_kw", "200").isEmpty() && sent("aa", "precond_window_min", "20").isEmpty());

        Map<String, String> d = new HashMap<String, String>();
        List<String> all = new ArrayList<String>();
        String json = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("../hmgapi-mod/settings.json")), "UTF-8");
        for (Object o : (List<?>) hmgapi.engine.Json.object(json).get("settings")) {
            Map<?, ?> s = (Map<?, ?>) o;
            d.put((String) s.get("key"), String.valueOf(s.get("default")));
        }
        for (String k : new String[] {"preconditioning", "precond_carplay", "precond_min_kw", "precond_window_min", "precond_arrival_m", "precond_max_starts"}) {
            check("settings.json has a default for " + k, d.containsKey(k));
            all.add(k);
            all.add(d.get(k));
        }
        String[] saved = all.toArray(new String[0]);
        check("settings.json's defaults, saved: as nothing saved", sent("aa", saved).equals(sent("aa")) && sent("cp", saved).equals(sent("cp")));
        PrecondCore.Config a = PrecondLoop.config(d), b = PrecondLoop.config(new HashMap<String, String>());
        check("... and the same thresholds", a.minDcKw == b.minDcKw && a.windowSeconds == b.windowSeconds
                && a.arrivalMeters == b.arrivalMeters && a.maxStartsPerRoute == b.maxStartsPerRoute);
    }

    static void testThread() throws Exception {
        final Api api = new Api();
        final Mem mem = new Mem();
        final CountDownLatch ended = new CountDownLatch(1);
        Runnable exit = new Runnable() {
            @Override
            public void run() {
                ended.countDown();
            }
        };
        PrecondLoop l = loop(api, mem, exit);
        api.hold = new CountDownLatch(1);   // HMG-API takes its time
        Thread t = l.start();
        long before = System.nanoTime();
        for (int i = 1; i <= 100; i++) {
            l.answer(facts(i, 1, 1), 0);
        }
        check("HMG-API not answering holds up no phone", (System.nanoTime() - before) / 1000000 < 500);
        api.hold.countDown();
        String s = "";
        for (int i = 0; i < 100 && !s.startsWith("ok 1 aa"); i++) {
            Thread.sleep(20);
            s = l.answer("precond", 0);
        }
        check("the thread takes it from there: " + s, s.startsWith("ok 1 aa 1 - 1 30000 1500 1 150 - - 0") || s.startsWith("ok 1 aa 2 - 1 30000 1500 1 150 - - 0"));
        check("... and the service ends with the accept loop, not with this thread", t.isDaemon() && t.isAlive() && ended.getCount() == 1);

        Mem broken = new Mem();
        broken.line = "broken";
        loop(new Api(), broken, exit).start();
        check("the thread dies: the service ends, for HMG-API to start it again", ended.await(5, TimeUnit.SECONDS));
    }

    // ---- the vehicle

    static RelayVehicle vehicle(Api api, final boolean may) {
        return new RelayVehicle(api, "egmp-aa-ev", new RelayVehicle.Owned(null, QUIET), new RelayVehicle.Permission() {
            @Override
            public boolean mayStart() {
                return may;
            }
        });
    }

    static void start(RelayVehicle v, int km, int min) throws Exception {
        v.write(PrecondCore.TX_ROUTE_KM, new int[] {km});
        v.write(PrecondCore.TX_REMAIN_MIN, new int[] {min});
        v.write(PrecondCore.TX_STATION, new int[] {2, 3});
    }

    static void stop(RelayVehicle v) throws Exception {
        v.write(PrecondCore.TX_ROUTE_KM, new int[] {PrecondCore.KM_INVALID});
        v.write(PrecondCore.TX_REMAIN_MIN, new int[] {PrecondCore.MIN_INVALID});
        v.write(PrecondCore.TX_STATION, new int[] {0, 0});
    }

    /** "" for a start that went through, "?" for one that failed on the way, else the refusal's code */
    static String startCode(RelayVehicle v) {
        try {
            start(v, 30, 20);
            return "";
        } catch (PrecondCore.Refused e) {
            return e.code;
        } catch (Exception e) {
            return "?";
        }
    }

    static void testVehicle() throws Exception {
        Api api = new Api();
        RelayVehicle v = vehicle(api, true);
        check("the readings", v.readEnabled() == 2 && v.readReady() == 1 && v.readIndicator() == 0);
        start(v, 30, 20);
        check("a start: asked whose it is, then auto-start with the route values", api.drain().equals("status | auto-start 30 20") && v.owned.owned);
        v.write(PrecondCore.TX_ROUTE_KM, new int[] {25});
        v.write(PrecondCore.TX_REMAIN_MIN, new int[] {17});
        check("new values: one route command", api.drain().equals("route 25 17"));
        api.status = "ok active (egmp-aa-ev)";
        stop(v);
        check("a stop: asked whose it is first, and no route values with it", api.drain().equals("status | stop") && !v.owned.owned);
        stop(v);
        check("nothing after a stop but another stop", api.drain().equals("status | stop"));

        for (String s : new String[] {"ok waiting (launchpad)", "ok off", "ok timed_out"}) {
            api.status = "ok off";
            start(v, 30, 20);
            api.drain();
            api.status = s;
            stop(v);
            check("not stopped: " + s, api.drain().equals("status") && !v.owned.owned);
        }
        start(v, 30, 20);
        api.drain();
        api.status = "ok something new entirely";
        stop(v);
        check("a status we don't know: ours is still stopped", api.drain().equals("status | stop"));
        stop(v);
        check("... and what isn't, isn't", api.drain().equals("status"));
        api.status = "ok off";
        start(v, 30, 20);
        api.drain();
        api.status = "HMG-API isn't running (hmgapid)";
        boolean threw = false;
        try {
            stop(v);
        } catch (Exception e) {
            threw = true;
        }
        check("HMG-API not there: the stop fails, for the core to try again", threw && v.owned.owned && api.drain().equals("status"));

        // who has it is asked before a start is recorded as ours: any answer but "nobody" or "you" ends it there
        String[][] holders = {
            {"ok waiting (launchpad)", "hands_off"},
            {"ok off (launchpad)", "hands_off"},
            {"refused: the owner hasn't allowed conditioning for egmp-aa-ev yet (HMG-API app: Mods, egmp-aa-ev)", "refused_permission"},
            {"refused: something new", "refused"},
            {"refused: the car's service failed (java.lang.IllegalStateException)", "status_unreadable"},
            {"HMG-API isn't running (hmgapid)", "status_unreadable"},
            {"ok off", ""},
            {"ok waiting (egmp-aa-ev)", ""},
            {"ok something new entirely", ""},
        };
        for (String[] a : holders) {
            RelayVehicle x = vehicle(api, true);
            api.status = a[0];
            api.drain();
            String code = startCode(x), sent = api.drain();
            check("before a start, " + a[0] + ": " + code + ", " + sent, code.equals(a[1]) && x.owned.owned == a[1].isEmpty()
                    && sent.equals(a[1].isEmpty() ? "status | auto-start 30 20" : "status"));
        }
        api.status = "ok off";

        String[][] answers = {
            {"refused: the pack is warm (24 °C / 75 °F; this car usually won't heat at 21 °C / 70 °F or warmer); add \"warm\" to send it anyway", "refused_warm"},
            {"refused: stopped by hand; automatic starts wait for a manual start", "refused_hand"},
            {"refused: the car didn't start conditioning last time; automatic starts wait for a manual start", "refused_timeout"},
            {"refused: the owner didn't allow conditioning for egmp-aa-ev (HMG-API app: Mods, egmp-aa-ev)", "refused_permission"},
            {"refused: the owner hasn't allowed conditioning for egmp-aa-ev yet (HMG-API app: Mods, egmp-aa-ev)", "refused_permission"},
            {"refused: Battery Conditioning is off in the car's EV settings", "refused"},
            {"refused: the car is already conditioning (controlled by the car)", "refused"},
            {"refused: something new", "refused"},
            {"ok already conditioning (launchpad)", "hands_off"},
            {"ok already conditioning (egmp-aa-ev)", ""},
            {"refused: the car's service failed (java.lang.IllegalStateException)", "?"},
            {"no answer from the vehicle service", "?"},
            {"HMG-API isn't running (hmgapid)", "?"},
        };
        for (String[] a : answers) {
            RelayVehicle x = vehicle(api, true);
            api.answer = a[0];
            String code = startCode(x);
            check(a[0] + ": " + code, code.equals(a[1]) && x.owned.owned == (a[1].isEmpty() || a[1].equals("?")));
        }
        api.answer = "ok";
        api.drain();
        check("not allowed to start: nothing sent", startCode(vehicle(api, false)).equals("refused") && api.drain().isEmpty());
        RelayVehicle x = vehicle(api, true);
        threw = false;
        try {
            x.write(PrecondCore.TX_STATION, new int[] {2, 3});
        } catch (PrecondCore.Refused e) {
            threw = true;
        }
        check("no start without route values", threw && api.drain().isEmpty());
        threw = false;
        try {
            x.write(21, new int[] {1});
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("nothing outside the profile", threw && api.drain().isEmpty());

        x = vehicle(api, true);
        start(x, 30, 20);
        api.answer = "refused: only the mod conditioning changes its route (not conditioning)";
        api.drain();
        threw = false;
        x.write(PrecondCore.TX_ROUTE_KM, new int[] {25});
        try {
            x.write(PrecondCore.TX_REMAIN_MIN, new int[] {17});
        } catch (PrecondCore.Lost e) {
            threw = true;
        }
        check("the request isn't ours any more: let go, nothing sent", threw && !x.owned.owned && api.drain().equals("route 25 17"));
    }

    public static void main(String[] a) throws Exception {
        testFacts();
        testQueue();
        testNotice();
        testSettings();
        testThread();
        testVehicle();
        System.out.println("PrecondLoopTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
