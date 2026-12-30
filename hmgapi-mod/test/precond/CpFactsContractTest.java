package com.google.android.projection.protocol;

import org.egmp.carplay.ev.app.CpPhone;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The CarPlay half and the relay service agree (hmgapi-mod/test/run.sh): what NextStop makes
 * of the iPhone's route, as the relay's own request ("facts 1 cp ..."), through PrecondFacts,
 * PrecondHub and PrecondCore to HMG-API's conditioning rules and a simulated car
 * (PrecondSim.World), and the answer back to NextStop and to the EV log. The two halves are
 * built apart, so nothing but this test would notice one of them changing the line.
 *
 * It starts at the numbers nextStopRead gives. That an iPhone sends them to these cars is
 * not known yet (docs/CAR-TEST-0.9.md).
 */
public final class CpFactsContractTest {
    static final int GPM = 10055, CARPLAY = 10077;   // where the two apps have a uid each
    static int passed, failed;
    static final List<String> LINES = new ArrayList<String>();

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static Object relay(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = Class.forName("dev.egmp.aaev.RelayService").getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    /** the unit with an iPhone on it, and an Android phone (world.aa) if a case brings one */
    static final class Drive implements CpPhone.Relay, CpPhone.Screen {
        final PrecondSim.World world;
        final CpPhone phone;
        final Object state = ContractTest.relayState();
        final List<String> log = new ArrayList<String>(), notices = new ArrayList<String>();
        String answer = "";
        boolean polling = true;

        Drive(String setting) throws Exception {
            world = new PrecondSim.World(true);
            world.settings.put("precond_carplay", setting);
            world.cpUp = false;   // this phone sends its own lines
            world.boot();
            phone = new CpPhone(this, this, 7);
        }

        /** as RelayService.serve does it for the CarPlay app */
        @Override
        public String exchange(String line) throws Exception {
            LINES.add(line);
            check("the CarPlay app may send it: " + line, (Boolean) relay("allowed",
                    new Class<?>[] {String.class, int.class, int.class, int.class}, line, CARPLAY, GPM, CARPLAY));
            check("it isn't logged by the service", (Boolean) relay("quiet", new Class<?>[] {String.class}, line));
            answer = (String) relay("answer", new Class<?>[] {state.getClass(), PrecondLoop.class, String.class, long.class},
                    state, world.loop, line, world.now);
            world.cpSeen = world.now;
            if (line.startsWith("facts ")) {
                PrecondFacts f = PrecondFacts.parse(line);
                check("comes back the same", f.line().equals(line));
                boolean charger = f.guide != 0 && !f.stops.isEmpty() && f.stops.get(0).maxPowerKw > 50;
                world.cpOn = charger ? "2 " + f.sid + " " + f.rt : "";
            } else {
                world.cpOn = "";
            }
            world.loop.step(world.now);
            return answer;
        }

        @Override
        public void log(String line) {
            log.add(line);
        }

        @Override
        public void notice(String text) {
            notices.add(text);
        }

        /** n times 5 s: NextStop's poll, then the relay and the car */
        Drive run(int n) {
            for (int i = 0; i < n; i++) {
                if (polling) {
                    phone.poll(world.now);
                }
                world.run(1);
            }
            return this;
        }

        String sent() {
            return world.sent();
        }

        String status(int field) {
            return world.status(field);
        }

        void good(String name) {
            for (String l : LINES) {
                String sid = l.split(" ")[l.startsWith("bye") ? 2 : 3];
                check(name + ": no session's number in a log", !log.toString().contains(sid) && !world.log.toString().contains(sid));
            }
            LINES.clear();
            world.good(name);   // empties its log
        }
    }

    static void aRoute() throws Exception {
        Drive d = new Drive("on");
        d.run(3);
        check("no route: nothing said, nothing asked", LINES.isEmpty() && d.sent().isEmpty());
        d.phone.stop(CpPhone.EXPECTED, 350000);
        d.phone.read[17] = 61000;   // on departure, Wh
        d.run(2);
        check("a charger, no distance yet: waits", d.sent().isEmpty() && d.status(4).equals("no_distance"));
        d.phone.at(90000, 4000);
        d.run(2);
        check("over the start window: waits", d.sent().isEmpty() && d.status(4).equals("too_far"));
        d.phone.at(60000, 2400);
        d.run(2);
        check("within it: started with Apple's distance and time", d.sent().equals("START 60/40"));
        check("requested, for the iPhone: " + d.answer, d.answer.startsWith("ok 1 cp 3 - 1 60000 2400 1 350 61000 - "));

        // the EV log in Google's app has it from the same answer
        Precond.sStatus = Precond.Status.parse(d.answer, android.os.SystemClock.uptimeMillis());
        Object[] row = EvDriveLog.buildRow(EvCar.now());
        check("the EV log: whose route, and its charger", "cp".equals(String.valueOf(row[EvDriveLog.column("precond_src")]))
                && ((Number) row[EvDriveLog.column("nav_charger_kw")]).intValue() == 350
                && ((Number) row[EvDriveLog.column("nav_rem_m")]).intValue() == 60000);

        d.world.car.indicator = 1;
        for (int m = 59000; m > 1000; m -= 1000) {
            d.phone.at(m, m / 25);
            d.run(1);
        }
        check("held on the way, one start", d.sent().isEmpty() && d.status(3).equals("4"));
        d.phone.state(CpPhone.REROUTING);
        d.run(6);
        check("a wrong turn: the request goes on", d.sent().isEmpty() && d.status(3).equals("4"));
        d.phone.state(CpPhone.GUIDING).at(1500, 100);
        d.run(1);
        d.phone.at(150, 20);
        d.run(1);
        check("within 200 m: stopped", d.sent().equals("STOP"));
        d.world.car.indicator = 0;
        d.run(4);
        check("done with this charger", d.sent().isEmpty() && d.status(3).equals("6"));

        d.phone.stop(CpPhone.EXPECTED, 150000);
        d.run(2);
        check("the next charger, no distance: not the last one's 150 m, and no start",
                d.sent().isEmpty() && d.status(4).equals("no_distance"));
        d.phone.at(40000, 1700);
        d.run(1);
        check("... with one: started", d.sent().equals("START 40/28"));
        d.phone.state(CpPhone.ARRIVED);
        d.run(1);
        check("Apple says arrived: stopped, whatever the distance", d.sent().equals("STOP"));
        d.phone.end();
        d.run(3);
        check("the end is told: nobody's route", d.sent().isEmpty() && d.status(2).equals("-") && d.status(5).equals("0"));
        d.good("a route");
    }

    /** a request running for a charger 30 km off */
    static Drive running() throws Exception {
        Drive d = new Drive("on");
        d.phone.stop(CpPhone.PERHAPS, 150000).at(30000, 1500);
        d.run(1);
        check("started", d.sent().equals("START 30/25"));
        return d;
    }

    static void ends() throws Exception {
        Drive d = running();
        d.phone.end();
        d.run(1);
        check("route ended: stopped", d.sent().equals("STOP"));
        d.good("route ended");

        d = running();
        d.phone.gone();
        check("unplugged: stopped at once", d.sent().equals("STOP") && LINES.get(LINES.size() - 1).startsWith("bye cp "));
        d.run(3);
        check("... and nothing after it", d.sent().isEmpty());
        d.phone.stop(CpPhone.PERHAPS, 150000).at(30000, 1500);
        d.run(1);
        check("the next phone starts anew", d.sent().equals("START 30/25"));
        d.good("unplugged");

        d = running();
        d.polling = false;
        d.run(5);
        check("the CarPlay app silent for 30 s: held", d.sent().isEmpty());
        d.run(1);
        check("... 35 s: stopped", d.sent().equals("STOP"));
        d.good("silent");

        d = running();
        d.phone.stop(0, 0).at(20000, 900);
        d.run(1);
        check("the next stop is no charger any more: stopped", d.sent().equals("STOP"));
        d.good("no charger");

        d = running();
        d.phone.read[1]++;
        d.phone.read[11] = CpPhone.EXPECTED;   // "perhaps" becomes "expected", with the same stations
        d.run(2);
        check("only the kind of charging stop changes: the request goes on", d.sent().isEmpty() && d.status(3).equals("3"));
        d.good("stop type");
    }

    static void age() throws Exception {
        Drive d = running();
        d.run(119);   // the heartbeat goes on, but the iPhone sends nothing new
        check("no news for just under 10 min: held", d.sent().isEmpty());
        d.run(3);
        check("over 10 min: stopped", d.sent().equals("STOP"));
        d.good("old data, held");

        d = running();
        for (int i = 0; i < 119; i++) {
            d.phone.unknown();
            d.run(1);
        }
        check("only messages we can't read, just under 10 min: held", d.sent().isEmpty());
        for (int i = 0; i < 3; i++) {
            d.phone.unknown();
            d.run(1);
        }
        check("... over 10 min: stopped", d.sent().equals("STOP"));
        d.good("unknown messages, held");

        d = new Drive("on");
        d.world.car.ready = 0;
        d.phone.stop(CpPhone.EXPECTED, 150000).at(30000, 1500);
        for (int i = 0; i < 17; i++) {
            d.world.car.ready = i < 14 ? 0 : 1;
            d.phone.unknown();
            d.run(1);
        }
        check("only messages we can't read for over 60 s: no start: " + d.status(4), d.sent().isEmpty() && d.status(4).equals("old_data"));
        d.good("unknown messages, start");

        d = new Drive("on");
        d.world.car.ready = 0;
        d.phone.stop(CpPhone.EXPECTED, 150000).at(30000, 1500);
        d.run(14);
        d.world.car.ready = 1;
        d.run(3);
        check("READY only when the news is over 60 s old: no start: " + d.status(4), d.sent().isEmpty() && d.status(4).equals("old_data"));
        d.phone.at(29000, 1450);
        d.run(1);
        check("... news: started", d.sent().equals("START 29/24") || d.sent().equals("START 29/25"));
        d.good("old data, start");

        d = new Drive("on");
        d.phone.stop(CpPhone.EXPECTED, 150000).at(30000, 1500).state(CpPhone.REROUTING);
        d.run(3);
        check("no start while it reroutes, or still loads the route", d.sent().isEmpty() && d.status(4).equals("rerouting"));
        check("... and it isn't taken for old: " + d.world.log, !d.world.log.toString().contains("no route data"));
        d.phone.state(CpPhone.GUIDING);
        d.run(1);
        check("... guiding: started", d.sent().equals("START 30/25"));
        d.good("rerouting");
    }

    /** what isn't a DC charger Apple Maps means to charge at never starts anything */
    static void others() throws Exception {
        int[][] stops = {{0, 0}, {-1, 0}, {CpPhone.HAND_PICKED, 0}, {CpPhone.PERHAPS, 0}, {CpPhone.EXPECTED, 0},
                {CpPhone.EXPECTED, 50000}, {4, 350000}};
        for (int[] s : stops) {
            Drive d = new Drive("on");
            d.phone.stop(s[0], s[1]).at(30000, 1500);
            d.run(4);
            check("type " + s[0] + ", " + s[1] + " W: nothing asked but the car's readings: " + d.world.asked,
                    d.sent().isEmpty() && !d.world.asked.toString().contains("auto-start") && d.status(3).equals("1"));
            d.good("type " + s[0]);
        }
    }

    static void settings() throws Exception {
        Drive d = new Drive("watch");
        d.phone.stop(CpPhone.EXPECTED, 350000).at(32000, 1620);
        d.run(4);
        d.phone.at(31000, 1500);
        d.run(4);
        int said = 0;
        for (String l : d.world.log) {
            said += l.equals("[cp] charger ahead: 350 kW, 32 km, 27 min (watch only)") ? 1 : 0;
        }
        check("watch only: the charger logged once, nothing started: " + d.world.asked,
                said == 1 && d.sent().isEmpty() && !d.world.asked.toString().contains("start"));
        check("... and the EV log and the learning still see it", d.answer.startsWith("ok 1 cp 0 - 1 31000 1500 1 350 "));
        d.good("watch only");

        d = new Drive("on");
        d.world.settings.put("preconditioning", "false");
        d.world.boot();
        d.phone.stop(CpPhone.EXPECTED, 350000).at(32000, 1620);
        d.run(4);
        check("\"Precondition the battery\" off: not for the iPhone either", d.sent().isEmpty());
        d.good("preconditioning off");

        // a new install: nothing saved, so HMG-API hands the relay no settings at all
        d = new Drive("on");
        d.world.settings.clear();
        d.world.boot();
        d.phone.stop(CpPhone.EXPECTED, 350000).at(32000, 1620);
        d.run(4);
        check("no setting ever saved: the iPhone's route starts nothing", d.sent().isEmpty() && !d.world.asked.toString().contains("start"));
        d.world.aa = PrecondSim.phone("aa");
        d.world.send(d.world.aa);
        d.run(2);
        check("... Android Auto's does", d.sent().equals("START 30/25") && d.status(2).equals("aa"));
        d.good("nothing saved");

        // the car's own setting: the notice, word for word, on the iPhone's screen once
        check("the notice is PrecondCore's: " + CpPhone.SETTING_OFF_NOTICE, PrecondCore.SETTING_OFF_NOTICE.equals(CpPhone.SETTING_OFF_NOTICE));
        d = new Drive("on");
        d.world.car.setting = 1;
        d.phone.stop(CpPhone.EXPECTED, 350000).at(32000, 1620);
        d.run(10);
        check("the car's Battery conditioning is off: one notice, no start: " + d.notices, d.sent().isEmpty()
                && d.notices.size() == 1 && d.notices.get(0).equals(PrecondCore.SETTING_OFF_NOTICE) && d.status(4).equals("setting_off:1"));
        d.phone.end();
        d.run(1);
        d.phone.stop(CpPhone.EXPECTED, 350000).at(32000, 1620);
        d.run(5);
        check("... and one for the next route", d.notices.size() == 2);
        d.good("setting off");
    }

    static void twoPhones() throws Exception {
        Drive d = new Drive("on");
        d.world.aa = PrecondSim.phone("aa");
        d.world.send(d.world.aa);
        d.run(1);
        check("Android Auto's request", d.sent().equals("START 30/25") && d.status(2).equals("aa"));
        d.phone.stop(CpPhone.EXPECTED, 350000).at(20000, 900);
        d.run(5);
        check("a route on the iPhone: Android Auto keeps it", d.sent().isEmpty() && d.status(2).equals("aa"));
        d.world.aa.end();
        d.world.send(d.world.aa);
        d.phone.at(19000, 850);
        d.run(2);
        check("its route over: stopped, and started anew for the iPhone", d.sent().equals("STOP START 19/14")
                || d.sent().equals("STOP START 19/15"));
        d.good("two phones");
    }

    /** any numbers at all from the native side: a line the relay takes, always */
    static void anything() throws Exception {
        final Random r = new Random(5);
        final int[] n = {0, 0};
        CpPhone p = new CpPhone(new CpPhone.Relay() {
            @Override
            public String exchange(String line) {
                n[0]++;
                if (line.startsWith("facts ") && !PrecondFacts.parse(line).line().equals(line)) {
                    n[1]++;
                }
                return "ok 1 cp 2 - 1 1 1 1 1 - - 0";
            }
        }, new CpPhone.Screen() {
            @Override
            public void log(String line) {
            }

            @Override
            public void notice(String text) {
            }
        }, 1);
        for (int i = 0; i < 100000; i++) {
            p.random(r);
            p.poll(i * 5000L);
            if (r.nextInt(50) == 0) {
                p.gone();
            }
        }
        check(n[0] + " lines from random numbers, " + n[1] + " changed on the way", n[0] > 50000 && n[1] == 0);
    }

    public static void main(String[] args) throws Exception {
        aRoute();
        ends();
        age();
        others();
        settings();
        twoPhones();
        anything();
        System.out.println("CpFactsContractTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
