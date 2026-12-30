package com.google.android.projection.protocol;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import hmgapi.vehicle.SimCar;

/**
 * The relay service's preconditioning (PrecondLoop and all below it) against HMG-API's own
 * conditioning rules and a simulated car: named cases, a crash at every write and command,
 * and random drives with two phones, crashes, a silent HMG-API and other mods.
 *
 * What must never be seen (World.look): a request of ours held without a journal, or 40 s
 * after both phones' apps went silent; more starts on a route than the setting allows;
 * somebody else's request stopped; "warm" or a manual "start"; a stop's key or a session's
 * id in the log.
 *
 *   PrecondSim [<first seed> <last seed>]     precond-sim.sh runs it, and again with each
 *                                             rule taken out, when it must fail
 */
public final class PrecondSim {
    static final String MOD = "egmp-aa-ev", OTHER = "launchpad", IONIQ5 = "NEEV23.USA.0000.V016.010.260903";
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            if (failed <= 20) {
                System.out.println("FAIL: " + name);
            }
        }
    }

    /** the relay's process dies here */
    static final class Crash extends Error {
    }

    /** a phone's half of the mod */
    static final class Phone {
        final String src;
        final String sid;
        long seq, t;
        int rt, guide;
        final List<NavProto.Destination> stops = new ArrayList<NavProto.Destination>();
        final List<NavProto.Remaining> rems = new ArrayList<NavProto.Remaining>();

        Phone(String src, long id) {
            this.src = src;
            sid = String.valueOf(700000000000000000L + id);
        }

        Phone go() {
            rt++;
            guide = 1;
            return this;
        }

        void end() {
            guide = 0;
            stops.clear();
            rems.clear();
        }

        /** the next stop; kw 0: not a charging stop */
        Phone stop(int kw, String name) {
            stops.clear();
            stops.add(new NavProto.Destination(0, kw != 0, -1, -1, kw == 0 ? -1 : kw, key(name)));
            return this;
        }

        static int key(String name) {
            return 0x5a000000 | name.hashCode() & 0xffffff;
        }

        Phone at(int meters, int seconds) {
            rems.clear();
            rems.add(new NavProto.Remaining(meters, seconds));
            return this;
        }

        String line() {
            PrecondFacts f = new PrecondFacts();
            f.src = src;
            f.sid = sid;
            f.seq = ++seq;
            f.rt = rt;
            f.guide = guide;
            f.t = t;
            f.stops = stops;
            f.rems = rems;
            return f.line();
        }
    }

    /** the unit: the car with HMG-API, the relay's process, its disk, and two phones */
    static final class World implements PrecondLoop.Api, PrecondLoop.Store {
        final SimCar car = new SimCar();
        final List<String> log = new ArrayList<String>(), asked = new ArrayList<String>();
        final Map<String, String> settings = new HashMap<String, String>();
        final Map<String, Integer> starts = new HashMap<String, Integer>();
        final File owned;
        String product = IONIQ5;
        long now = 1000000;
        PrecondLoop loop;
        String disk;
        Phone aa = new Phone("aa", 1), cp = new Phone("cp", 2);
        boolean aaUp = true, cpUp = true;
        // faults
        boolean hmgUp = true, loseAnswer, settingsFail, diskFail;
        int crashAt = -1, points;   // the crashAt-th write or command, counted before and after each
        // for look()
        long aaSeen = now, cpSeen = now, hmgSince = now;
        String wrong = "";

        World(boolean carplay) throws Exception {
            owned = File.createTempFile("owned", "");
            owned.deleteOnExit();
            owned.delete();
            settings.put("preconditioning", "true");
            settings.put("precond_carplay", carplay ? "on" : "watch");
            settings.put("precond_max_starts", "3");
            car.now = now;
        }

        World(Phone p) throws Exception {
            this(true);
            if (p.src.equals("aa")) {
                aa = p;
            } else {
                cp = p;
            }
            boot();
            send(p);
        }

        // ---- the relay's process

        void boot() {
            loop = new PrecondLoop(this, this, owned, MOD, product, new PrecondCore.Logger() {
                @Override
                public void log(String msg) {
                    log.add(msg);
                }
            }, null);
            guarded(null);
        }

        /** begin (line null) or one line and what follows; a crash restarts the process */
        void guarded(String line) {
            for (int i = 0; ; i++) {
                try {
                    if (line == null || i > 0) {
                        loop.begin(now);
                    } else {
                        loop.answer(line, now);
                        loop.step(now);
                    }
                    return;
                } catch (Crash e) {
                    loop = new PrecondLoop(this, this, owned, MOD, product, new PrecondCore.Logger() {
                        @Override
                        public void log(String msg) {
                            log.add(msg);
                        }
                    }, null);
                    line = null;
                }
            }
        }

        private void point() {
            if (++points == crashAt) {
                throw new Crash();
            }
        }

        // ---- HMG-API

        @Override
        public String command(String name, String... args) throws Exception {
            String a = String.join(" ", args);
            asked.add(a);
            if (!name.equals("conditioning") || a.startsWith("start") || a.contains("warm")) {
                wrong = "asked for " + a;
            }
            point();
            if (!hmgUp) {
                throw new Exception("HMG-API isn't running (hmgapid)");
            }
            String before = car.holder();
            if (args[0].equals("stop") && before != null && !before.equals(MOD)) {
                wrong = "stopped " + before + "'s";
            }
            String answer;
            try {
                answer = car.command(MOD, args);
            } finally {
                if (args[0].equals("auto-start") && !MOD.equals(before) && MOD.equals(car.holder())) {
                    String route = disk == null || !disk.startsWith("1 ") ? "" : disk.substring(2).split(";")[0];
                    Integer n = starts.get(route);
                    starts.put(route, n == null ? 1 : n + 1);
                }
            }
            point();
            if (loseAnswer) {
                loseAnswer = false;
                throw new Exception("no answer from the vehicle service");
            }
            return answer;
        }

        @Override
        public Map<String, String> vehicle(String... names) throws Exception {
            if (!hmgUp) {
                throw new Exception("HMG-API isn't running (hmgapid)");
            }
            return car.readings();
        }

        @Override
        public Map<String, String> settings() throws Exception {
            if (settingsFail || !hmgUp) {
                throw new Exception("HMG-API isn't running (hmgapid)");
            }
            return new HashMap<String, String>(settings);
        }

        // ---- the disk

        @Override
        public String get() {
            return disk;
        }

        @Override
        public void put(String line) throws Exception {
            point();
            if (diskFail) {
                throw new java.io.IOException("can't write precond.journal");
            }
            disk = line;
            point();
        }

        // ---- time and the phones

        /** real news from the phone */
        void send(Phone p) {
            p.t = now;
            beat(p);
        }

        /** its half's heartbeat: the same again */
        void beat(Phone p) {
            guarded(p.line());
            if (p == aa) {
                aaSeen = now;
            } else {
                cpSeen = now;
            }
        }

        /** n times 5 s */
        void run(int n) {
            for (int i = 0; i < n; i++) {
                now += 5000;
                car.now = now;
                if (aaUp && aa.guide != 0) {
                    beat(aa);
                }
                if (cpUp && cp.guide != 0) {
                    beat(cp);
                }
                guarded("precond");   // as step() alone: the status changes nothing
                car.tick(MOD, OTHER);
                look();
            }
        }

        void other(String... args) {
            try {
                car.command(OTHER, args);
            } catch (Exception e) {
                // refused
            }
        }

        void look() {
            boolean mine = MOD.equals(car.holder());
            if (!hmgUp) {
                hmgSince = now;
            }
            if (mine && (disk == null || !disk.startsWith("1"))) {
                wrong = "held without a journal";
            }
            if (mine && now - aaSeen > 40000 && now - cpSeen > 40000 && now - hmgSince > 75000) {
                wrong = "held with both phones' apps silent for " + (now - Math.max(aaSeen, cpSeen)) / 1000 + " s";
            }
            int max = Integer.parseInt(settings.get("precond_max_starts"));
            for (Map.Entry<String, Integer> e : starts.entrySet()) {
                if (e.getValue() > max) {
                    wrong = e.getValue() + " starts on a route";
                }
            }
            if (log.size() > 500) {
                quietLog();
            }
        }

        /** no session id and no stop's key in what was logged */
        void quietLog() {
            for (String l : log) {
                if (l.matches(".*(5a[0-9a-f]{6}|[0-9]{9}).*")) {   // a key in hex, or it or an id in decimal
                    wrong = "logged: " + l;
                }
            }
            log.clear();
        }

        String sent() {
            String s = String.join(" ", car.sent);
            car.sent.clear();
            return s;
        }

        /** a field of the status line: 2 source, 3 state, 4 wait code */
        String status(int field) {
            return loop.answer("precond", now).split(" ")[field];
        }

        void good(String name) {
            quietLog();
            check(name + ": " + wrong, wrong.isEmpty());
        }
    }

    static Phone phone(String src) {
        return new Phone(src, 7).go().stop(150, "Electrify America").at(30000, 1500);
    }

    // ---- named cases ----------------------------------------------------------------------

    static void bothPhones(String src) throws Exception {
        Phone p = phone(src);
        World w = new World(p);
        w.run(1);
        check(src + ": starts with the phone's distance and time", w.sent().equals("START 30/25"));
        check(src + ": the status names the phone, requested", w.status(2).equals(src) && w.status(3).equals("3"));
        w.car.indicator = 1;
        w.run(3);
        check(src + ": active", w.status(3).equals("4") && w.sent().isEmpty());
        w.send(p.at(150, 20));
        check(src + ": arrived: stopped at once", w.sent().equals("STOP"));
        w.car.indicator = 0;
        w.run(3);
        check(src + ": done, no request in the journal", w.status(3).equals("6") && !PrecondLoop.held(w.disk));
        w.good(src);

        p = phone(src);
        w = new World(p);
        w.run(1);
        w.sent();
        w.aaUp = w.cpUp = false;
        w.run(6);
        check(src + ": its app dead for 30 s: held", w.sent().isEmpty() && MOD.equals(w.car.holder()));
        w.run(1);
        check(src + ": ... 35 s: stopped", w.sent().equals("STOP") && w.car.holder() == null);
        w.aaUp = w.cpUp = true;
        w.run(4);
        check(src + ": ... back on the same route: starts again", w.sent().equals("START 30/25"));
        for (int i = 0; i < 4; i++) {
            w.aaUp = w.cpUp = false;
            w.run(8);
            w.aaUp = w.cpUp = true;
            w.send(p);
            w.run(4);
        }
        check(src + ": ... but only as often as a route may", w.sent().equals("STOP START 30/25 STOP") && w.status(4).equals("start_limit"));
        w.good(src + " silences");
    }

    static void restarts() throws Exception {
        World w = new World(phone("aa"));
        w.run(1);
        w.sent();
        w.now += 20000;
        w.car.now = w.now;
        w.boot();
        check("the relay restarts: what it left running is stopped", w.sent().equals("STOP"));
        w.run(20);
        check("... and this route gets no more", w.sent().isEmpty() && w.status(4).equals("restarted"));
        w.boot();
        w.run(20);
        check("... nor after a second restart", w.sent().isEmpty() && w.status(4).equals("restarted"));
        w.aa.end();
        w.send(w.aa);
        w.send(w.aa.go().stop(150, "Electrify America").at(20000, 1200));
        w.run(2);
        check("... the next route does", w.sent().equals("START 20/20"));
        w.good("restarts");

        w = new World(true);
        w.disk = "1";   // 0.9.0-beta.2's
        w.car.command(MOD, "auto-start", "9", "9");
        w.sent();
        w.boot();
        check("beta 2's journal: cancelled", w.sent().equals("STOP"));
        w.aa = phone("aa");
        w.send(w.aa);
        w.run(4);
        check("... and no route barred", w.sent().equals("START 30/25"));
        w.good("beta 2's journal");
    }

    static void twoPhones() throws Exception {
        World w = new World(phone("aa").stop(0, "home"));
        w.cp = new Phone("cp", 9).go().stop(150, "X").at(20000, 900);
        w.send(w.cp);
        w.run(5);
        check("both guide: the first one has it, nothing sent for the other", w.sent().isEmpty() && w.status(2).equals("aa"));
        w.aa.end();
        w.send(w.aa);
        w.run(2);
        check("... its route ends: the other's charger starts", w.sent().equals("START 20/15") && w.status(2).equals("cp"));
        w.good("two phones");

        w = new World(phone("aa"));
        w.run(1);
        w.sent();
        w.cp = new Phone("cp", 9).go().stop(150, "X").at(20000, 900);
        w.send(w.cp);
        w.run(4);
        check("held for one, the other begins: kept", w.sent().isEmpty());
        w.guarded("bye aa " + w.aa.sid);
        w.aaUp = false;
        w.run(3);
        check("handed over: stopped, then a new start", w.sent().equals("STOP START 20/15"));
        w.good("handover");

        // both guide while nobody has it (the relay just came up): the one that began last
        w = new World(true);
        w.settings.put("preconditioning", "false");
        w.boot();
        w.aa = phone("aa").stop(0, "home");
        w.send(w.aa);
        w.now += 5000;
        w.cp = new Phone("cp", 9).go().stop(150, "X").at(20000, 900);
        w.send(w.cp);
        check("off for both: the first keeps the route state", w.status(2).equals("aa") && w.status(3).equals("0"));
        w.good("both off");

        // the iPhone only watched: Android Auto takes over
        w = new World(false);
        w.boot();
        w.cp = phone("cp");
        w.send(w.cp);
        w.run(2);
        check("watched: the status shows its route", w.status(2).equals("cp") && w.status(9).equals("150") && w.sent().isEmpty());
        w.aa = new Phone("aa", 8).go().stop(150, "Y").at(10000, 1200);
        w.send(w.aa);
        w.run(2);
        check("a watched iPhone never keeps Android Auto from it", w.sent().equals("START 10/20") && w.status(2).equals("aa"));
        w.good("watched and Android Auto");
    }

    static void watchOnly() throws Exception {
        World w = new World(false);
        w.boot();
        w.cp = phone("cp").stop(350, "Ionity").at(32000, 1600);
        w.send(w.cp);
        w.run(40);
        int lines = 0;
        for (String l : w.log) {
            lines += l.equals("[cp] charger ahead: 350 kW, 32 km, 27 min (watch only)") ? 1 : 0;
        }
        check("watch: the charger is logged once: " + w.log, lines == 1);
        w.send(w.cp.at(100, 10));
        w.cp.end();
        w.send(w.cp);
        w.guarded("bye cp " + w.cp.sid);
        w.run(3);
        check("watch: nothing asked of HMG-API: " + w.asked, w.asked.isEmpty() && w.disk == null);
        w.good("watch");

        w = new World(true);
        w.product = "OSPEEV.USA.0000.V016.010.260903";
        w.boot();
        w.aa = phone("aa");
        w.send(w.aa);
        w.run(10);
        check("another EV: nothing asked, the route known", w.asked.isEmpty() && w.status(9).equals("150") && w.status(3).equals("0"));

        w = new World(phone("cp"));
        w.run(1);
        w.sent();
        w.settings.put("precond_carplay", "off");
        w.run(3);
        check("switched off during a request: stopped", w.sent().equals("STOP"));
        w.settings.put("precond_carplay", "on");
        w.run(6);
        check("... on again: starts", w.sent().equals("START 30/25"));
        w.settings.put("precond_min_kw", "200");
        w.run(3);
        check("a threshold changed: the current route too", w.sent().equals("STOP"));
        w.good("settings");
    }

    static void dataAge() throws Exception {
        World w = new World(phone("cp"));
        w.run(1);
        w.sent();
        w.cp.guide = 2;
        w.send(w.cp);
        w.run(20);
        check("cp: rerouting holds what runs", w.sent().isEmpty() && MOD.equals(w.car.holder()));
        w.cp.guide = 1;
        w.send(w.cp);
        w.run(118);
        check("cp: no news for 9 min 50 s: held", w.sent().isEmpty());
        w.run(4);
        check("cp: ... over 10 min: stopped, heartbeats or not", w.sent().equals("STOP"));
        w.run(20);
        check("cp: ... and not started on old news", w.sent().isEmpty());
        w.send(w.cp);
        w.run(3);
        check("cp: ... news starts it", w.sent().equals("START 30/25"));
        w.good("data age");

        w = new World(phone("cp").at(30000, 6000));
        w.run(13);   // 65 s without news, too far until the owner widens the window
        w.settings.put("precond_window_min", "120");
        w.run(4);
        check("cp: no start on data over 60 s old", w.sent().isEmpty() && w.status(4).equals("old_data"));
        w.cp.guide = 2;
        w.send(w.cp);
        w.run(4);
        check("cp: no start while rerouting", w.sent().isEmpty() && w.status(4).equals("rerouting"));
        w.cp.guide = 1;
        w.send(w.cp);
        w.run(1);
        check("cp: ... then it starts", w.sent().equals("START 30/100"));

        w = new World(phone("aa"));
        w.aa.guide = 2;
        w.beat(w.aa);
        w.now += 200000;
        w.run(1);
        check("aa: may start while rerouting, as before", w.sent().equals("START 30/25"));
        w.good("Android Auto's rules");
    }

    static void refusals() throws Exception {
        World w = new World(phone("aa"));
        w.car.pack = 25;
        w.run(20);
        check("a warm pack: waits, nothing counted or left in the journal: " + w.status(4) + " " + w.disk,
                w.sent().isEmpty() && w.status(4).equals("refused_warm") && w.status(3).equals("2") && w.disk == null);
        int n = 0;
        for (String a : w.asked) {
            n += a.startsWith("auto-start") ? 1 : 0;
        }
        check("... asked once in 5 min: " + n, n == 1);
        w.car.pack = 5;
        w.run(60);
        check("... cooled: starts", w.sent().equals("START 30/25"));
        w.good("warm");

        w = new World(phone("aa"));
        w.run(1);
        w.sent();
        w.other("stop");
        w.sent();
        w.run(130);
        check("stopped by hand: let go, nothing more for this stop", w.sent().isEmpty() && w.status(3).equals("6"));
        w.send(w.aa.stop(350, "Next"));
        w.run(130);
        check("... nor for the next one this drive", w.sent().isEmpty() && w.status(4).equals("refused_hand"));
        w.car.newDrive();
        w.run(61);
        check("... a new drive may", w.sent().equals("START 30/25"));
        w.good("by hand");

        w = new World(phone("aa").at(20000, 1000));
        w.run(1);
        w.sent();
        w.run(40);
        check("HMG-API's own time limit: stopped once, no second try", w.sent().equals("STOP") && w.status(3).equals("6"));
        w.send(w.aa.stop(350, "Next"));
        w.run(3);
        check("... the next stop waits: " + w.status(4), w.sent().isEmpty() && w.status(4).equals("refused_timeout"));
        w.good("timeout");

        for (String answer : new String[] {"no", ""}) {
            w = new World(true);
            w.car.permission = answer;
            w.boot();
            w.aa = phone("aa");
            w.send(w.aa);
            w.run(3);
            check("the owner didn't allow it: " + w.status(4), w.sent().isEmpty() && w.status(4).equals("refused_permission"));
            w.car.permission = "yes";
            w.run(60);
            check("... allowed: starts", w.sent().equals("START 30/25"));
            w.car.permission = "no";
            w.run(1);
            check("... taken back: stopped", w.sent().equals("STOP") && w.car.holder() == null);
            w.good("permission");
        }

        w = new World(true);
        w.other("start");
        w.sent();
        w.boot();
        w.aa = phone("aa");
        w.send(w.aa);
        w.run(3);
        check("another mod's request: hands off", w.sent().isEmpty() && w.status(3).equals("7") && w.status(4).equals("hands_off"));
        w.aa.end();
        w.send(w.aa);
        w.run(3);
        check("... and theirs goes on after our route", w.sent().isEmpty() && OTHER.equals(w.car.holder()));
        w.good("hands off");

        // the car breaks off a start: HMG-API calls that "refused" too, but it may have been taken
        w = new World(phone("aa"));
        w.car.breaks = true;
        w.run(1);
        String s = w.sent();
        check("a start the car broke off is cancelled: " + s, s.equals("START 30/25 STOP") && w.car.holder() == null);
        w.run(20);
        check("... and not tried again for this stop", w.sent().isEmpty() && w.status(3).equals("6"));
        w.good("broken off");

        w = new World(phone("aa"));
        w.loseAnswer = true;
        w.run(1);
        check("an answer that got lost: cancelled", w.sent().equals("START 30/25 STOP") && w.car.holder() == null);
        w.good("lost answer");
    }

    static void faults() throws Exception {
        World w = new World(true);
        w.settingsFail = true;
        w.boot();
        w.aa = phone("aa");
        w.send(w.aa);
        w.run(5);
        check("settings never read: nothing starts", w.sent().isEmpty() && w.status(4).equals("settings_unreadable"));
        w.settingsFail = false;
        w.run(2);
        check("... read: starts", w.sent().equals("START 30/25"));
        w.settingsFail = true;
        w.run(10);
        check("... lost again: the last ones count", w.sent().isEmpty() && MOD.equals(w.car.holder()));
        w.good("settings unreadable");

        w = new World(phone("aa"));
        w.diskFail = true;
        w.run(5);
        check("a journal that can't be written: no start", w.sent().isEmpty() && w.status(4).equals("journal") && w.status(3).equals("8"));
        w.good("no journal");

        w = new World(phone("aa"));
        w.car.unreadable = true;
        w.run(5);
        check("the car doesn't answer: no start", w.sent().isEmpty() && w.status(4).equals("status_unreadable"));
        w.car.unreadable = false;
        w.car.setting = 1;
        w.run(1);
        String first = w.loop.answer(w.aa.line(), w.now), second = w.loop.answer(w.aa.line(), w.now);
        check("the car's setting off: one notice, to the phone whose route it is: " + first + " / " + second,
                w.status(4).equals("setting_off:1") && first.endsWith(" 1") && second.endsWith(" 0"));
        w.good("unreadable");

        w = new World(phone("aa"));
        w.run(1);
        w.sent();
        w.hmgUp = false;
        w.aa.end();
        w.send(w.aa);
        w.run(30);
        check("HMG-API down at the end of the route: the journal stays", w.sent().isEmpty() && PrecondLoop.held(w.disk));
        w.hmgUp = true;
        w.run(13);
        check("... stopped within a minute of its return", w.sent().equals("STOP"));
        w.run(2);
        check("... and the journal clear", !PrecondLoop.held(w.disk));
        w.good("HMG-API down");
    }

    /** a drive with a start, a refresh, an arrival and a second stop, broken off at every point in turn */
    static void crashes() throws Exception {
        int points = 0;
        for (int at = 1; at == 1 || at <= points; at++) {
            for (String src : new String[] {"aa", "cp"}) {
                World w = new World(true);
                w.crashAt = at;
                w.boot();
                Phone p = phone(src);
                if (src.equals("aa")) {
                    w.aa = p;
                } else {
                    w.cp = p;
                }
                w.send(p);
                w.run(2);
                w.car.indicator = 1;
                w.run(2);
                w.send(p.at(150, 20));
                w.car.indicator = 0;
                w.run(2);
                w.send(p.stop(150, "Second").at(9000, 700));
                w.run(3);
                p.end();
                w.send(p);
                w.run(3);
                points = Math.max(points, w.points);
                check("crash at " + at + " (" + src + "): nothing left on, " + w.car.holder() + " " + w.disk,
                        w.car.holder() == null && !PrecondLoop.held(w.disk));
                w.good("crash at " + at + " (" + src + ")");
            }
        }
        check("the drive has its writes and commands: " + points, points > 20);
    }

    // ---- random drives -----------------------------------------------------------------------

    static long started;

    static void random(int seed) throws Exception {
        Random r = new Random(seed);
        World w = new World(true);
        w.aa = new Phone("aa", 1000000L * seed + 1);
        w.cp = new Phone("cp", 1000000L * seed + 500001);
        w.boot();
        int sessions = 1;
        for (int k = 0; k < 250 && w.wrong.isEmpty(); k++) {
            if (r.nextInt(4) == 0) {   // what went wrong mends
                w.hmgUp = w.aaUp = w.cpUp = true;
                w.settingsFail = w.car.unreadable = false;
                w.car.ready = 1;
                w.car.setting = 2;
                w.settings.put("preconditioning", "true");
            }
            Phone p = r.nextBoolean() ? w.aa : w.cp;
            switch (r.nextInt(26)) {
                case 0: case 1: if (p.guide == 0) p.go(); break;
                case 2: p.end(); break;
                case 3: if (p.guide != 0) p.guide = 2; break;
                case 4: if (p.guide != 0) p.guide = 1; break;
                case 5: case 6: case 7: p.stop(new int[] {0, 7, 50, 51, 150, 350, 350, 250}[r.nextInt(8)], "n" + r.nextInt(3)); break;
                case 8: case 9: case 10: p.at(r.nextInt(60000), r.nextInt(4000)); break;
                case 11: w.car.indicator = r.nextInt(2); break;
                case 12:
                    w.car.ready = r.nextInt(5) == 0 ? 0 : 1;
                    if (w.car.ready == 0) w.car.newDrive();
                    break;
                case 13: w.car.setting = r.nextInt(4) == 0 ? 1 : 2; break;
                case 14: w.car.unreadable = r.nextInt(4) == 0; break;
                case 15: w.aaUp = r.nextInt(3) > 0; break;
                case 16: w.cpUp = r.nextInt(3) > 0; break;
                case 17: if (r.nextInt(3) == 0) w.boot(); break;
                case 18: w.other(r.nextBoolean() ? "stop" : "start"); break;
                case 19: w.car.newDrive(); break;
                case 20: w.car.pack = r.nextInt(25); break;
                case 21:
                    w.guarded("bye " + p.src + " " + p.sid);
                    if (p == w.aa) {
                        w.aa = new Phone("aa", 1000000L * seed + ++sessions);
                    } else {
                        w.cp = new Phone("cp", 1000000L * seed + 500000 + ++sessions);
                    }
                    break;
                case 22:
                    w.hmgUp = r.nextInt(3) > 0;
                    w.settingsFail = r.nextInt(4) == 0;
                    break;
                case 23: w.crashAt = w.points + 1 + r.nextInt(4); break;
                case 24: w.loseAnswer = r.nextBoolean(); w.car.breaks = r.nextInt(3) == 0; break;
                default: w.settings.put(r.nextBoolean() ? "preconditioning" : "x", r.nextInt(4) > 0 ? "true" : "false"); break;
            }
            p = r.nextBoolean() ? w.aa : w.cp;
            if (p == w.aa ? w.aaUp : w.cpUp) {
                w.send(p);
            }
            w.run(1 + r.nextInt(3));
        }
        for (int n : w.starts.values()) {
            started += n;
        }
        w.good("seed " + seed);
        // all of it ends: nothing of ours is left on
        w.hmgUp = true;
        w.car.unreadable = w.loseAnswer = w.car.breaks = w.settingsFail = false;
        w.crashAt = -1;
        w.car.indicator = 0;
        w.aa.end();
        w.cp.end();
        w.send(w.aa);
        w.send(w.cp);
        w.run(30);
        check("seed " + seed + " ends clean: " + w.car.holder() + " " + w.disk, !MOD.equals(w.car.holder()) && !PrecondLoop.held(w.disk));
    }

    public static void main(String[] a) throws Exception {
        bothPhones("aa");
        bothPhones("cp");
        restarts();
        twoPhones();
        watchOnly();
        dataAge();
        refusals();
        faults();
        crashes();
        int from = a.length > 1 ? Integer.parseInt(a[0]) : 0, to = a.length > 1 ? Integer.parseInt(a[1]) : 500;
        for (int seed = from; seed < to; seed++) {
            random(seed);
        }
        System.out.println("PrecondSim: " + passed + " passed, " + failed + " failed (seeds " + from + " to " + to + ", " + started + " starts)");
        if (failed > 0) System.exit(1);
    }
}
