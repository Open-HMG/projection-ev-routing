package dev.egmp.aaev;

import java.util.ArrayList;
import java.util.List;

/**
 * Host test for RelayService.answer: what the relay service asks HMG-API for,
 * and what it tells GPM, for each request (hmgapi-mod/test/run.sh). The fake
 * answers like HMG-API 1.0.0's Commands (hmgapi.vehicle.Commands): route values
 * and "route" (the holder only), a mod's own automatic stop doesn't block its
 * next start, a warm pack is refused, and an automatic start the car didn't
 * take within the activation time blocks automatic starts until a manual one.
 */
public final class RelayTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static final class FakeHmgApi implements RelayService.Commands {
        final List<String> calls = new ArrayList<String>();
        String holder;   // who conditions (null: nobody)
        boolean auto, manualStop, timedOut, warmPack;
        boolean status;   // answers "conditioning status" (HMG-API after 1.0.0)

        @Override
        public String command(String name, String... a) throws Exception {
            calls.add(name + " " + String.join(" ", a));
            if (!"conditioning".equals(name)) throw new Exception("not declared in mod.json (vehicle commands): " + name);
            if ("status".equals(a[0]) && status) {
                return holder == null ? (timedOut ? "ok timed_out (egmp-aa-ev)" : "ok off") : "ok active (" + holder + ")";
            }
            if ("stop".equals(a[0])) {
                if (holder == null) return "ok not conditioning";
                if (!(auto && "egmp-aa-ev".equals(holder))) manualStop = true;
                holder = null;
                return "ok conditioning stopped";
            }
            if ("route".equals(a[0])) {
                if (!"egmp-aa-ev".equals(holder)) {
                    throw new Exception("refused: only the mod conditioning changes its route (" + (holder == null ? "not conditioning" : holder) + ")");
                }
                return "ok conditioning route " + a[1] + " km " + a[2] + " min";
            }
            boolean isAuto = "auto-start".equals(a[0]);
            if (!isAuto && !"start".equals(a[0])) throw new Exception("refused: conditioning start|auto-start|stop|route|status");
            if (isAuto && manualStop) throw new Exception("refused: stopped by hand; automatic starts wait for a manual start");
            if (isAuto && timedOut) throw new Exception("refused: the car didn't start conditioning last time; automatic starts wait for a manual start");
            if (holder != null) return "ok already conditioning (" + holder + ")";
            if (warmPack) throw new Exception("refused: the pack is warm (24 °C / 75 °F; this car usually won't heat at 21 °C / 70 °F or warmer); add \"warm\" to send it anyway");
            holder = "egmp-aa-ev";
            auto = isAuto;
            return "ok conditioning started";
        }

        /** HMG-API's own tick: the indicator never came on in time */
        void timeOut() {
            holder = null;
            timedOut = true;
        }
    }

    static String holderOf(final String reply) {
        return RelayService.holderNow(new RelayService.Commands() {
            public String command(String name, String... a) {
                return reply;
            }
        });
    }

    public static void main(String[] args) {
        FakeHmgApi api = new FakeHmgApi();
        RelayService.Owned own = new RelayService.Owned(null);
        RelayService.Owned own2 = new RelayService.Owned(null);
        check("a stop before any start isn't sent", RelayService.answer(api, own, "stop").equals("ok not ours to stop") && api.calls.isEmpty());
        check("ping", RelayService.answer(api, own, "ping").equals("ok") && api.calls.isEmpty());

        String r = RelayService.answer(api, own, "start 30 20");
        check("start -> auto-start with the route values: " + api.calls, api.calls.get(0).equals("conditioning auto-start 30 20"));
        check("start answered ok", r.equals("ok conditioning started"));

        r = RelayService.answer(api, own, "start 30 20");
        check("a second start, ours already: ok", r.startsWith("ok already conditioning (egmp-aa-ev)"));

        api.calls.clear();
        r = RelayService.answer(api, own, "route 25 17");
        check("route -> conditioning route: " + api.calls, api.calls.get(0).equals("conditioning route 25 17"));
        check("route answered ok: " + r, r.equals("ok conditioning route 25 km 17 min"));

        r = RelayService.answer(api, own, "stop");
        check("stop", r.equals("ok conditioning stopped"));

        r = RelayService.answer(api, own, "start 30 20");
        check("after our own stop the next automatic start goes (1.0.0): " + r, r.equals("ok conditioning started"));

        api.timeOut();
        r = RelayService.answer(api, own, "route 22 15");
        check("HMG-API stopped it (the car didn't take it in time): the route update is refused: " + r, r.startsWith("err refused: only the mod conditioning"));
        check("... and it isn't ours any more", !own.owned);
        api.calls.clear();
        check("... so Precond's cancel isn't sent", RelayService.answer(api, own, "stop").equals("ok not ours to stop") && api.calls.isEmpty());
        r = RelayService.answer(api, own, "start 30 20");
        check("after a timeout automatic starts wait for a manual one: " + r, r.startsWith("err refused: the car didn't start"));
        check("... and it isn't marked ours", !own.owned);

        FakeHmgApi warm = new FakeHmgApi();
        warm.warmPack = true;
        RelayService.Owned own4 = new RelayService.Owned(null);
        r = RelayService.answer(warm, own4, "start 30 20");
        check("a warm pack: refused, err to Precond: " + r, r.startsWith("err refused: the pack is warm") && !own4.owned);

        FakeHmgApi other = new FakeHmgApi();
        other.holder = "launchpad";
        r = RelayService.answer(other, own2, "start 30 20");
        check("someone else's conditioning is never ours: " + r, r.startsWith("err already conditioning (launchpad)"));
        other.calls.clear();
        r = RelayService.answer(other, own2, "stop");
        check("... so Precond's cancel after that refusal doesn't stop theirs: " + r, r.equals("ok not ours to stop") && other.calls.isEmpty() && "launchpad".equals(other.holder));

        // someone took over (the owner stopped ours and started their own)
        RelayService.Owned own3 = new RelayService.Owned(null);
        own3.set(true);
        RelayService.Commands patched = new RelayService.Commands() {
            public String command(String name, String... a) throws Exception {
                if ("route".equals(a[0])) throw new Exception("refused: only the mod conditioning changes its route (launchpad)");
                throw new Exception("unexpected " + a[0]);
            }
        };
        r = RelayService.answer(patched, own3, "route 20 12");
        check("a route refusal naming another holder: err, and not ours any more: " + r, r.startsWith("err refused: only") && !own3.owned);
        check("... so the cancel that follows isn't sent", RelayService.answer(patched, own3, "stop").equals("ok not ours to stop"));

        // HMG-API with "conditioning status": a stale ownership file doesn't stop someone else's
        FakeHmgApi st = new FakeHmgApi();
        st.status = true;
        RelayService.Owned own5 = new RelayService.Owned(null);
        RelayService.answer(st, own5, "start 30 20");
        st.calls.clear();
        r = RelayService.answer(st, own5, "stop");
        check("status says ours: the stop goes: " + r + " " + st.calls, r.equals("ok conditioning stopped")
                && st.calls.equals(java.util.Arrays.asList("conditioning status", "conditioning stop")));
        RelayService.answer(st, own5, "start 30 20");
        st.holder = "owner";   // the owner stopped ours by hand and started their own
        st.calls.clear();
        r = RelayService.answer(st, own5, "stop");
        check("status names another holder: not sent, not ours any more: " + r, r.equals("ok not ours to stop (owner)")
                && !st.calls.contains("conditioning stop") && !own5.owned && "owner".equals(st.holder));
        FakeHmgApi st2 = new FakeHmgApi();
        st2.status = true;
        RelayService.Owned own6 = new RelayService.Owned(null);
        RelayService.answer(st2, own6, "start 30 20");
        st2.timeOut();
        st2.calls.clear();
        r = RelayService.answer(st2, own6, "stop");
        check("timed out (nothing running): not sent: " + r, r.equals("ok not ours to stop") && !st2.calls.contains("conditioning stop") && !own6.owned);
        check("holder parsing", "egmp-aa-ev".equals(holderOf("ok waiting (egmp-aa-ev)")) && "".equals(holderOf("ok stopping (egmp-aa-ev)"))
                && "".equals(holderOf("ok off")) && holderOf("conditioning: what?") == null);

        // the shared state (learned values, preconditioning journal): never an HMG-API call
        FakeHmgApi none = new FakeHmgApi();
        RelayService.Owned ownS = new RelayService.Owned(null);
        RelayService.State st0 = new RelayService.State(null);
        check("get before anything is learned: ok -", RelayService.answer(none, ownS, st0, "get capacity_wh").equals("ok -"));
        check("put capacity", RelayService.answer(none, ownS, st0, "put capacity_wh 62900 1").equals("ok"));
        check("... read back", RelayService.answer(none, ownS, st0, "get capacity_wh").equals("ok 62900 1"));
        check("put the DC curve Maps gets", RelayService.answer(none, ownS, st0,
                "put dc_curve 0:230000 16264:235000 31471:228000 33359:135000 50354:135000 50983:70000 53501:48500 56648:33500 59795:25500 61684:17000 62943:12000").equals("ok"));
        check("put ChargeLearn's lines (joined by ;)", RelayService.answer(none, ownS, st0,
                "put charge_curve 2.8 3;1.0 1;0.9 1").equals("ok"));
        check("... read back whole", RelayService.answer(none, ownS, st0, "get charge_curve").equals("ok 2.8 3;1.0 1;0.9 1"));
        check("a value that isn't numbers is refused", RelayService.answer(none, ownS, st0, "put road_scale 1 2; rm -rf /").startsWith("err bad value"));
        check("... and the old value kept", RelayService.answer(none, ownS, st0, "get road_scale").equals("ok -"));
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 700; i++) big.append('1');
        check("a value over State.MAX is refused", RelayService.answer(none, ownS, st0, "put road_scale " + big).startsWith("err bad value"));
        check("an unknown key is refused", RelayService.answer(none, ownS, st0, "put vin 123").startsWith("err unknown key")
                && RelayService.answer(none, ownS, st0, "get ../../etc/passwd").startsWith("err unknown key"));
        check("put without a value", RelayService.answer(none, ownS, st0, "put road_scale").startsWith("err"));
        check("forget", RelayService.answer(none, ownS, st0, "forget capacity_wh").equals("ok")
                && RelayService.answer(none, ownS, st0, "get capacity_wh").equals("ok -"));
        check("journal empty", RelayService.answer(none, ownS, st0, "journal").equals("ok 0"));
        check("journal set", RelayService.answer(none, ownS, st0, "journal 1").equals("ok")
                && RelayService.answer(none, ownS, st0, "journal").equals("ok 1"));
        check("journal cleared", RelayService.answer(none, ownS, st0, "journal 0").equals("ok")
                && RelayService.answer(none, ownS, st0, "journal").equals("ok 0"));
        check("journal: anything else refused", RelayService.answer(none, ownS, st0, "journal 2").startsWith("err"));
        check("the consumption key: nothing yet, then kept as the others", RelayService.answer(none, ownS, st0, "get consumption").equals("ok -")
                && RelayService.answer(none, ownS, st0, "put consumption 1 149.4 41 45.9 -7").equals("ok")
                && RelayService.answer(none, ownS, st0, "get consumption").equals("ok 1 149.4 41 45.9 -7"));

        // tell and hear: what one half tells the other now, in memory only
        check("hear before anything is told: ok -", RelayService.answer(none, ownS, st0, "hear carplay").equals("ok -"));
        check("tell", RelayService.liveAnswer(st0, "tell carplay 0 50000 -1", "tell carplay 0 50000 -1".split(" "), 100000).equals("ok"));
        check("... heard with its age in seconds", RelayService.liveAnswer(st0, "hear carplay", "hear carplay".split(" "), 100999).equals("ok 0 0 50000 -1")
                && RelayService.liveAnswer(st0, "hear carplay", "hear carplay".split(" "), 131000).equals("ok 31 0 50000 -1"));
        check("a newer one takes its place", RelayService.answer(none, ownS, st0, "tell carplay 7 8").equals("ok")
                && RelayService.answer(none, ownS, st0, "hear carplay").matches("ok [0-9]+ 7 8"));
        check("tell takes the values put does, no others", RelayService.answer(none, ownS, st0, "tell carplay a name").startsWith("err bad value")
                && RelayService.answer(none, ownS, st0, "tell carplay " + big).startsWith("err bad value")
                && RelayService.answer(none, ownS, st0, "tell carplay").startsWith("err")
                && RelayService.answer(none, ownS, st0, "hear carplay").endsWith(" 7 8"));
        check("only its own keys", RelayService.answer(none, ownS, st0, "tell capacity_wh 1 1").startsWith("err unknown key")
                && RelayService.answer(none, ownS, st0, "hear dc_curve").startsWith("err unknown key")
                && RelayService.answer(none, ownS, st0, "put carplay 1").startsWith("err unknown key")
                && RelayService.answer(none, ownS, st0, "tell").startsWith("err") && RelayService.answer(none, ownS, st0, "hear carplay 1").startsWith("err"));
        check("neither fills the log; a put is still logged", RelayService.quiet("tell carplay 7 8") && RelayService.quiet("hear carplay")
                && !RelayService.quiet("put road_scale 1 2"));
        check("the state never reaches HMG-API: " + none.calls, none.calls.isEmpty());
        try {
            java.io.File dir = java.nio.file.Files.createTempDirectory("relay-state").toFile();
            RelayService.State a = new RelayService.State(new java.io.File(dir, "state"));
            RelayService.answer(none, ownS, a, "put road_scale 18.5 20");
            RelayService.answer(none, ownS, a, "journal 1");
            RelayService.State b = new RelayService.State(new java.io.File(dir, "state"));   // a restart
            check("kept across a restart (files in the data folder)", RelayService.answer(none, ownS, b, "get road_scale").equals("ok 18.5 20")
                    && RelayService.answer(none, ownS, b, "journal").equals("ok 1"));
            RelayService.answer(none, ownS, b, "tell carplay 1 2");
            check("what was told: heard, no file, gone after a restart", RelayService.answer(none, ownS, b, "hear carplay").endsWith(" 1 2")
                    && !new java.io.File(dir, "state/carplay").exists()
                    && RelayService.answer(none, ownS, new RelayService.State(new java.io.File(dir, "state")), "hear carplay").equals("ok -"));
            check("no temporary files left", !new java.io.File(dir, "state/road_scale.tmp").exists());
            RelayService.answer(none, ownS, b, "forget road_scale");
            RelayService.answer(none, ownS, b, "journal 0");
            check("forget and journal 0 delete the files", !new java.io.File(dir, "state/road_scale").exists()
                    && !new java.io.File(dir, "state/precond.journal").exists());
        } catch (Exception e) {
            check("state files: " + e, false);
        }

        // who may ask: GPM (uid 10050 here), system, root anything; the CarPlay app (10060) only reads
        int gpm = 10050, cp = 10060;
        check("GPM may write", RelayService.allowed("put capacity_wh 62900 1", gpm, gpm, cp)
                && RelayService.allowed("start 30 20", gpm, gpm, cp));
        check("system and root may ask anything", RelayService.allowed("stop", 1000, gpm, cp) && RelayService.allowed("journal 1", 0, gpm, cp));
        check("CarPlay may read", RelayService.allowed("get dc_curve", cp, gpm, cp) && RelayService.allowed("ping", cp, gpm, cp)
                && RelayService.allowed("journal", cp, gpm, cp));
        check("CarPlay may tell and hear", RelayService.allowed("tell carplay 1 2", cp, gpm, cp) && RelayService.allowed("hear carplay", cp, gpm, cp)
                && RelayService.allowed("tell carplay 1 2", gpm, gpm, cp) && RelayService.allowed("hear carplay", gpm, gpm, cp)
                && !RelayService.allowed("hear carplay", 10070, gpm, cp));
        check("CarPlay may not write or condition", !RelayService.allowed("put capacity_wh 1 1", cp, gpm, cp)
                && !RelayService.allowed("forget dc_curve", cp, gpm, cp) && !RelayService.allowed("journal 0", cp, gpm, cp)
                && !RelayService.allowed("start 30 20", cp, gpm, cp) && !RelayService.allowed("stop", cp, gpm, cp));
        check("another app may not ask", !RelayService.allowed("get dc_curve", 10070, gpm, cp) && !RelayService.allowed("ping", 10070, gpm, cp));
        check("CarPlay's uid not found (-1): nobody gets its rights", !RelayService.allowed("get dc_curve", -1, gpm, -1));
        check("GPM's uid not found (-1): a peer without credentials isn't GPM", !RelayService.allowed("stop", -1, -1, cp));
        check("another app is refused before its request is read", !RelayService.known(10070, gpm, cp) && !RelayService.known(-1, -1, -1)
                && RelayService.known(gpm, gpm, cp) && RelayService.known(cp, gpm, cp) && RelayService.known(1000, gpm, cp) && RelayService.known(0, gpm, cp));

        check("km out of range", RelayService.answer(api, own, "start 2047 20").startsWith("err"));
        check("minutes out of range", RelayService.answer(api, own, "route 10 1023").startsWith("err"));
        check("not a number", RelayService.answer(api, own, "start ten 20").startsWith("err"));
        check("unknown request", RelayService.answer(api, own, "charge_door open").startsWith("err unknown"));
        check("empty request", RelayService.answer(api, own, "").startsWith("err"));

        System.out.println("RelayTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
