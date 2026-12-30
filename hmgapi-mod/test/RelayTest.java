package dev.egmp.aaev;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.android.projection.protocol.PrecondCore;
import com.google.android.projection.protocol.PrecondLoop;

/**
 * Host test for RelayService.answer (hmgapi-mod/test/run.sh): what the service keeps for
 * the mod's halves, which requests go to the preconditioning (PrecondLoop, tested in
 * test/precond), who may ask what, and what gets into the log.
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

    /** HMG-API, only to see that it's never asked by the accept thread */
    static final List<String> asked = new ArrayList<String>();
    static final PrecondLoop.Api API = new PrecondLoop.Api() {
        @Override
        public String command(String name, String... args) {
            asked.add(name + " " + String.join(" ", args));
            return "ok";
        }

        @Override
        public Map<String, String> vehicle(String... names) {
            asked.add("vehicle");
            return new HashMap<String, String>();
        }

        @Override
        public Map<String, String> settings() {
            asked.add("settings");
            return new HashMap<String, String>();
        }
    };

    static PrecondLoop loop(RelayService.State state) {
        return new PrecondLoop(API, RelayService.precondJournal(state), null, "egmp-aa-ev", "", new PrecondCore.Logger() {
            @Override
            public void log(String msg) {
            }
        }, null);
    }

    static String ask(RelayService.State state, String line) {
        return RelayService.answer(state, loop(state), line, 100000);
    }

    public static void main(String[] args) {
        // the shared state (learned values): never an HMG-API call
        RelayService.State st0 = new RelayService.State(null);
        check("ping", ask(st0, "ping").equals("ok"));
        check("get before anything is learned: ok -", ask(st0, "get capacity_wh").equals("ok -"));
        check("put capacity", ask(st0, "put capacity_wh 62900 1").equals("ok"));
        check("... read back", ask(st0, "get capacity_wh").equals("ok 62900 1"));
        check("put the DC curve Maps gets", ask(st0,
                "put dc_curve 0:230000 16264:235000 31471:228000 33359:135000 50354:135000 50983:70000 53501:48500 56648:33500 59795:25500 61684:17000 62943:12000").equals("ok"));
        check("put ChargeLearn's lines (joined by ;)", ask(st0,
                "put charge_curve 2.8 3;1.0 1;0.9 1").equals("ok"));
        check("... read back whole", ask(st0, "get charge_curve").equals("ok 2.8 3;1.0 1;0.9 1"));
        check("a value that isn't numbers is refused", ask(st0, "put road_scale 1 2; rm -rf /").startsWith("err bad value"));
        check("... and the old value kept", ask(st0, "get road_scale").equals("ok -"));
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 700; i++) big.append('1');
        check("a value over State.MAX is refused", ask(st0, "put road_scale " + big).startsWith("err bad value"));
        check("an unknown key is refused", ask(st0, "put vin 123").startsWith("err unknown key")
                && ask(st0, "get ../../etc/passwd").startsWith("err unknown key"));
        check("put without a value", ask(st0, "put road_scale").startsWith("err"));
        check("forget", ask(st0, "forget capacity_wh").equals("ok")
                && ask(st0, "get capacity_wh").equals("ok -"));
        check("journal empty", ask(st0, "journal").equals("ok 0"));
        try {
            RelayService.precondJournal(st0).put("1 1 5 2;2 99 1");
            check("journal: a request may be ours", ask(st0, "journal").equals("ok 1"));
            RelayService.precondJournal(st0).put("0 1 5 2;2 99 1");
            check("journal: over, its routes still named", ask(st0, "journal").equals("ok 0"));
            RelayService.precondJournal(st0).put(null);
            check("journal: nothing", ask(st0, "journal").equals("ok 0") && RelayService.precondJournal(st0).get() == null);
        } catch (Exception e) {
            check("journal: " + e, false);
        }
        check("the journal is only read", ask(st0, "journal 1").startsWith("err") && ask(st0, "journal 0").startsWith("err")
                && ask(st0, "journal").equals("ok 0"));
        check("the consumption key: nothing yet, then kept as the others", ask(st0, "get consumption").equals("ok -")
                && ask(st0, "put consumption 1 149.4 41 45.9 -7").equals("ok")
                && ask(st0, "get consumption").equals("ok 1 149.4 41 45.9 -7"));

        // tell and hear: what one half tells the other now, in memory only
        check("hear before anything is told: ok -", ask(st0, "hear carplay").equals("ok -"));
        check("tell", RelayService.liveAnswer(st0, "tell carplay 0 50000 -1", "tell carplay 0 50000 -1".split(" "), 100000).equals("ok"));
        check("... heard with its age in seconds", RelayService.liveAnswer(st0, "hear carplay", "hear carplay".split(" "), 100999).equals("ok 0 0 50000 -1")
                && RelayService.liveAnswer(st0, "hear carplay", "hear carplay".split(" "), 131000).equals("ok 31 0 50000 -1"));
        check("a newer one takes its place", ask(st0, "tell carplay 7 8").equals("ok")
                && ask(st0, "hear carplay").matches("ok [0-9]+ 7 8"));
        check("tell takes the values put does, no others", ask(st0, "tell carplay a name").startsWith("err bad value")
                && ask(st0, "tell carplay " + big).startsWith("err bad value")
                && ask(st0, "tell carplay").startsWith("err")
                && ask(st0, "hear carplay").endsWith(" 7 8"));
        check("only its own keys", ask(st0, "tell capacity_wh 1 1").startsWith("err unknown key")
                && ask(st0, "hear dc_curve").startsWith("err unknown key")
                && ask(st0, "put carplay 1").startsWith("err unknown key")
                && ask(st0, "tell").startsWith("err") && ask(st0, "hear carplay 1").startsWith("err"));
        check("neither fills the log; a put is still logged", RelayService.quiet("tell carplay 7 8") && RelayService.quiet("hear carplay")
                && !RelayService.quiet("put road_scale 1 2"));
        // the preconditioning: answered from what was last published, by a thread that asks nobody
        check("the status before any route", ask(st0, "precond").equals("ok 1 - 0 - 0 - - 0 - - - 0"));
        check("facts are answered with the status", ask(st0, "facts 1 aa 5 1 1 1 1000 1:150:-:-:7 30000:1500").equals("ok 1 - 0 - 0 - - 0 - - - 0"));
        check("bye", ask(st0, "bye aa 5").equals("ok"));
        check("bad facts", ask(st0, "facts 1 aa 5").equals("err bad facts") && ask(st0, "bye aa").equals("err bad bye"));
        check("what 0.9.0-beta.2 asked for is gone", ask(st0, "start 30 20").equals("err unknown request")
                && ask(st0, "route 30 20").equals("err unknown request") && ask(st0, "stop").equals("err unknown request"));
        check("unknown and empty requests", ask(st0, "charge_door open").startsWith("err unknown") && ask(st0, "").startsWith("err unknown"));
        check("none of it asks HMG-API: " + asked, asked.isEmpty());
        check("none of it is logged", RelayService.quiet("facts 1 aa 5 1 1 1 1000 - -") && RelayService.quiet("bye aa 5") && RelayService.quiet("precond")
                && RelayService.verb("facts 1 aa 5 1 1 1 1000 - -").equals("facts"));
        try {
            java.io.File dir = java.nio.file.Files.createTempDirectory("relay-state").toFile();
            RelayService.State a = new RelayService.State(new java.io.File(dir, "state"));
            ask(a, "put road_scale 18.5 20");
            RelayService.precondJournal(a).put("1 1 5 2");
            RelayService.State b = new RelayService.State(new java.io.File(dir, "state"));   // a restart
            check("kept across a restart (files in the data folder)", ask(b, "get road_scale").equals("ok 18.5 20")
                    && ask(b, "journal").equals("ok 1"));
            ask(b, "tell carplay 1 2");
            check("what was told: heard, no file, gone after a restart", ask(b, "hear carplay").endsWith(" 1 2")
                    && !new java.io.File(dir, "state/carplay").exists()
                    && ask(new RelayService.State(new java.io.File(dir, "state")), "hear carplay").equals("ok -"));
            java.io.File journal = new java.io.File(dir, "state/precond.journal");
            for (String damaged : new String[] {"", "\0\0\0\0\0\0\0\0\n"}) {
                java.io.FileOutputStream out = new java.io.FileOutputStream(journal);
                out.write(damaged.getBytes("UTF-8"));
                out.close();
                check("a damaged journal: a request may be ours", "1".equals(RelayService.precondJournal(b).get()) && ask(b, "journal").equals("ok 1"));
            }
            check("no temporary files left", !new java.io.File(dir, "state/road_scale.tmp").exists());
            ask(b, "forget road_scale");
            RelayService.precondJournal(b).put(null);
            check("forget and an empty journal delete the files", !new java.io.File(dir, "state/road_scale").exists()
                    && !new java.io.File(dir, "state/precond.journal").exists());
        } catch (Exception e) {
            check("state files: " + e, false);
        }

        // who may ask: GPM (uid 10050 here), system, root anything; the CarPlay app (10060) only reads
        int gpm = 10050, cp = 10060;
        check("GPM may write", RelayService.allowed("put capacity_wh 62900 1", gpm, gpm, cp)
                && RelayService.allowed("facts 1 aa 5 1 1 1 1000 - -", gpm, gpm, cp) && RelayService.allowed("journal", gpm, gpm, cp));
        check("system and root may ask anything", RelayService.allowed("forget road_scale", 1000, gpm, cp) && RelayService.allowed("bye aa 5", 0, gpm, cp));
        check("CarPlay may read", RelayService.allowed("get dc_curve", cp, gpm, cp) && RelayService.allowed("ping", cp, gpm, cp)
                && RelayService.allowed("precond", cp, gpm, cp));
        check("CarPlay may speak for the iPhone, not for Android Auto", RelayService.allowed("facts 1 cp 5 1 1 1 1000 - -", cp, gpm, cp)
                && RelayService.allowed("bye cp 5", cp, gpm, cp) && !RelayService.allowed("facts 1 aa 5 1 1 1 1000 - -", cp, gpm, cp)
                && !RelayService.allowed("bye aa 5", cp, gpm, cp) && !RelayService.allowed("facts 1  cp", cp, gpm, cp));
        check("CarPlay may tell and hear", RelayService.allowed("tell carplay 1 2", cp, gpm, cp) && RelayService.allowed("hear carplay", cp, gpm, cp)
                && RelayService.allowed("tell carplay 1 2", gpm, gpm, cp) && RelayService.allowed("hear carplay", gpm, gpm, cp)
                && !RelayService.allowed("hear carplay", 10070, gpm, cp));
        check("CarPlay may not write", !RelayService.allowed("put capacity_wh 1 1", cp, gpm, cp)
                && !RelayService.allowed("forget dc_curve", cp, gpm, cp) && !RelayService.allowed("journal", cp, gpm, cp));
        check("another app may not ask", !RelayService.allowed("get dc_curve", 10070, gpm, cp) && !RelayService.allowed("ping", 10070, gpm, cp));
        check("CarPlay's uid not found (-1): nobody gets its rights", !RelayService.allowed("get dc_curve", -1, gpm, -1));
        check("GPM's uid not found (-1): a peer without credentials isn't GPM", !RelayService.allowed("ping", -1, -1, cp));
        check("another app is refused before its request is read", !RelayService.known(10070, gpm, cp) && !RelayService.known(-1, -1, -1)
                && RelayService.known(gpm, gpm, cp) && RelayService.known(cp, gpm, cp) && RelayService.known(1000, gpm, cp) && RelayService.known(0, gpm, cp));

        RelayService.Refusals r = new RelayService.Refusals();
        check("the first refused request is logged", "refused a request from uid 10070".equals(r.line("a request", 10070, 5)));
        int lines = 0;
        for (int i = 1; i <= 250; i++) {   // 50 apps asking for 100 s
            lines += r.line("a request", 10071 + i % 50, 5 + i * 400) == null ? 0 : 1;
        }
        check("... then one a minute at most: " + lines, lines == 1);
        check("... which says how many there were", "refused put from uid 10060 (and 100 more before it)".equals(r.line("put", 10060, 5 + 251 * 400 + 60000)));

        System.out.println("RelayTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
