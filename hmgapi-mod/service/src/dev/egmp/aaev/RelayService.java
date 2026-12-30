package dev.egmp.aaev;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

import com.google.android.projection.protocol.PrecondCore;
import com.google.android.projection.protocol.PrecondLoop;

import hmgapi.client.HmgApi;

/**
 * The mod's "relay" service (mod.json services, user system): decides on the automatic
 * battery preconditioning for both phones and sends it as HMG-API's "conditioning"
 * command (PrecondLoop), and keeps what the mod's halves share (State).
 *
 * HMG-API answers vehicle commands only for a mod's own service or app (it knows a
 * service by its session), never for code running inside another app such as GPM. So the
 * Android Auto half (GPM: Precond, Relay) and the CarPlay half connect to this service's
 * abstract socket. One line per connection, and one line back, "ok ..." or "err ...":
 *
 *   ping                      -> ok
 *   facts 1 <aa|cp> ...       -> the preconditioning status; a phone's route as it is now
 *                                (PrecondFacts has the fields)
 *   bye <aa|cp> <sid>         -> ok: that phone session ended
 *   precond                   -> the preconditioning status, read only
 *
 * The status is what the core last published (PrecondHub.status):
 *   ok 1 <aa|cp|-> <state> <wait|-> <guiding> <m> <s> <station> <kW> <departWh> <chargeS> <notice>
 * notice is 1 once a route, in an answer to the facts of the phone whose route it is: tell
 * the driver that the car's own Battery conditioning setting is off.
 *
 * What the mod has learned about the car is kept in its own data folder (State), so that
 * each app process of the mod reads one copy: GPM's (Android Auto), where the learning
 * runs, and the CarPlay half's (com.tcc.iap2server), which can't read GPM's private files.
 * (HMG-API's publish/use only works inside one process.)
 *
 *   get <key>                 -> ok <value>, or "ok -" when there is none
 *   put <key> <value>         -> ok
 *   forget <key>              -> ok
 *   journal                   -> ok 1 / ok 0: a preconditioning request may be ours
 *
 * The keys (State.KEYS) and their values:
 *   capacity_wh   "<Wh> <1|0>": usable capacity learned from the BMS energy, 1 when
 *                 from charges at 60% or more (EvModelSender.sharedCapacity: the Wh Maps
 *                 gets, rounded to 100 Wh as the dc_curve ends)
 *   road_scale    "<sum> <n>": RoadLearn's file
 *   charge_curve  ChargeLearn's file, its lines joined by ";"
 *   dc_curve      "<Wh>:<W> ..." the DC charge curve Maps gets (block 4.1): 11
 *                 points, energy at this car's capacity, charger-side power,
 *                 learned where ChargeLearn has learned
 *   consumption   what Apple Maps' consumption figures are adjusted by (SharedState.consumption):
 *                 "1 <Wh/km at 100 to 140 km/h|-> <stretches> <Wh/km for the cold> <C|->"
 * A value is numbers, spaces, ':' and ';' only, at most State.MAX characters.
 * GPM writes them (the mod's SharedState, after each change); the CarPlay half
 * reads them.
 *
 * And, in memory only (State.LIVE_KEYS, gone when the service restarts), what one half
 * tells the other now, under the same rules for a value:
 *
 *   tell carplay <values>     -> ok
 *   hear carplay              -> ok <age in s> <values>, or "ok -" when nothing was told
 *
 * Who may ask (allowed()): GPM, system and root anything; the CarPlay service app, where
 * it has a uid of its own, only ping, get, tell, hear, precond, and facts and bye as cp.
 * Anyone else is refused (the peer's uid is checked). The accept loop only checks, queues
 * and answers, so that one slow answer of the car never holds up a phone's half.
 */
public final class RelayService {
    static final String MOD = "egmp-aa-ev";
    static final String SOCKET = "egmp-aa-ev.relay";
    static final String GPM = "com.google.android.projection.sink";
    /** the CarPlay half runs in the iAP2 service app */
    static final String CARPLAY = "com.tcc.iap2server";
    static final int SYSTEM_UID = 1000;
    /** a caller sends its line at once; the accept loop serves one at a time */
    static final int READ_MS = 2000;
    static final String TAG = "EvPrecond";

    private RelayService() {}

    public static void main(String[] args) throws Exception {
        HmgApi api = HmgApi.connect();
        String data = System.getenv("HMGAPI_DATA");
        State state = new State(data == null ? null : new java.io.File(data, "state"));
        String who = api.mod();
        // how HMG-API names a holder: MOD, or egmp-aa-ev-standalone for that build
        String mod = who != null && who.startsWith(MOD) ? who : MOD;
        PrecondLoop loop = new PrecondLoop(precondApi(api), precondJournal(state),
                data == null ? null : new java.io.File(data, "conditioning.owned"), mod,
                prop("ro.build.product"), new PrecondCore.Logger() {
                    @Override
                    public void log(String msg) {
                        RelayService.log(msg);
                        android.util.Log.i(TAG, msg);
                    }
                }, new Runnable() {
                    @Override
                    public void run() {
                        Runtime.getRuntime().halt(1);   // HMG-API starts the service again
                    }
                });
        int gpm = uidOf(GPM);
        int carplay = uidOf(CARPLAY);
        LocalServerSocket server = new LocalServerSocket(SOCKET);
        log("relay up as " + who + " on @" + SOCKET + " (GPM uid " + gpm + ", CarPlay uid " + carplay + ")");
        loop.start();   // only now: a second copy of the service never gets here
        while (true) {
            LocalSocket c = server.accept();
            try {
                serve(state, loop, c, gpm, carplay);
            } catch (Throwable t) {
                log("request failed: " + t);
            } finally {
                closeAccepted(c, android.os.Build.VERSION.SDK_INT);
            }
        }
    }

    static PrecondLoop.Api precondApi(final HmgApi api) {
        return new PrecondLoop.Api() {
            @Override
            public String command(String name, String... args) throws Exception {
                return api.command(name, args);
            }

            @Override
            public Map<String, String> vehicle(String... names) throws Exception {
                return api.vehicle(names);
            }

            @Override
            public Map<String, String> settings() throws Exception {   // only what was saved: see Api.settings
                org.json.JSONObject o = api.settings();
                Map<String, String> m = new HashMap<String, String>();
                for (java.util.Iterator<?> it = o.keys(); it.hasNext();) {
                    String k = String.valueOf(it.next());
                    m.put(k, String.valueOf(o.opt(k)));
                }
                return m;
            }
        };
    }

    static PrecondLoop.Store precondJournal(final State state) {
        return new PrecondLoop.Store() {
            @Override
            public String get() throws Exception {
                String line = state.get(State.JOURNAL);
                // damaged: what it said isn't known, so a request may be running
                return line == null && state.has(State.JOURNAL) ? "1" : line;
            }

            @Override
            public void put(String line) throws Exception {
                if (line == null) {
                    state.forget(State.JOURNAL);
                } else {
                    state.put(State.JOURNAL, line);
                }
            }
        };
    }

    static String prop(String key) {
        try {
            return (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class).invoke(null, key, "");
        } catch (Exception e) {
            return "";
        }
    }

    // Only the accept loop uses this. KitKat can leave the accepted fd marked
    // as externally owned, so LocalSocket.close() drops it without closing it.
    // See HMG-API vehicle Hub.close. The SDK does not expose libcore.
    private static java.lang.reflect.Method closeFd;
    private static boolean warned;

    static void closeAccepted(LocalSocket socket, int sdk) {
        FileDescriptor fd = null;
        if (sdk == 19) {
            try {
                fd = socket.getFileDescriptor();
            } catch (RuntimeException ignored) {
                // Still close the wrapper.
            }
        }
        try {
            socket.close();
            // Never retry a failed close or close a saved integer fd.
            if (fd != null && fd.valid()) {
                if (closeFd == null) {
                    closeFd = Class.forName("libcore.io.IoUtils").getMethod("close", FileDescriptor.class);
                }
                closeFd.invoke(null, fd);
            }
        } catch (Exception e) {
            if (!warned) {
                log("accepted socket close failed: " + e);
                warned = true;
            }
        }
    }

    static void serve(State state, PrecondLoop loop, LocalSocket c, int gpm, int carplay) throws Exception {
        c.setSoTimeout(READ_MS);
        OutputStream out = c.getOutputStream();
        Credentials cr = c.getPeerCredentials();
        int uid = cr == null ? -1 : cr.getUid();
        if (!known(uid, gpm, carplay)) {
            // refused before reading: a stranger can't hold the (one at a time) relay for the read timeout
            out.write(("err not allowed for uid " + uid + "\n").getBytes("UTF-8"));
            refused("a request", uid);
            return;
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
        String line = in.readLine();
        line = line == null ? "" : line.trim();
        if (!allowed(line, uid, gpm, carplay)) {
            out.write(("err not allowed for uid " + uid + "\n").getBytes("UTF-8"));
            refused(verb(line), uid);
            return;
        }
        String answer = answer(state, loop, line, android.os.SystemClock.elapsedRealtime());
        if (!quiet(line)) {
            log(line + " -> " + answer);
        }
        out.write((answer + "\n").getBytes("UTF-8"));
        out.flush();
    }

    private static final Refusals REFUSALS = new Refusals();

    private static void refused(String what, int uid) {
        String line = REFUSALS.line(what, uid, android.os.SystemClock.elapsedRealtime());
        if (line != null) {
            log(line);
        }
    }

    /**
     * Refused requests in the log: a line a minute at most, with how many there were since the
     * last one. The HMG-API app shows only the log's last 40 lines, and those are for the
     * preconditioning. The accept loop's alone.
     */
    static final class Refusals {
        static final long EVERY_MS = 60 * 1000L;
        private boolean any;
        private long at;
        private int more;

        /** the line for this one, or null when it isn't its turn */
        String line(String what, int uid, long now) {
            if (any && now - at < EVERY_MS) {
                more++;
                return null;
            }
            String l = "refused " + what + " from uid " + uid + (more == 0 ? "" : " (and " + more + " more before it)");
            any = true;
            at = now;
            more = 0;
            return l;
        }
    }

    /** the request's first word */
    static String verb(String line) {
        int sp = line.indexOf(' ');
        return sp < 0 ? line : line.substring(0, sp);
    }

    /**
     * Reads aren't logged, nor what the halves tell each other: they ask often. A phone's
     * facts and bye never are, for what they name (its session, the stops); PrecondLoop
     * logs what they change.
     */
    static boolean quiet(String line) {
        return QUIET.contains(verb(line));
    }

    private static final java.util.List<String> QUIET =
            java.util.Arrays.asList("ping", "get", "journal", "tell", "hear", "facts", "bye", "precond");

    /** a uid that may ask anything at all (allowed() then checks the request): GPM, system, root, the CarPlay app */
    static boolean known(int uid, int gpm, int carplay) {
        return (uid == gpm && gpm > 0) || uid == SYSTEM_UID || uid == 0 || (uid == carplay && carplay > 0);
    }

    /**
     * May this uid make this request? GPM, system and root anything; the CarPlay
     * service app (where it has a uid of its own) only reads (ping, get, hear, precond),
     * tells what's kept in memory (tell), and speaks for the iPhone (facts and bye as cp).
     */
    static boolean allowed(String line, int uid, int gpm, int carplay) {
        if ((uid == gpm && gpm > 0) || uid == SYSTEM_UID || uid == 0) {
            return true;
        }
        if (uid == carplay && carplay > 0) {
            String v = verb(line);
            return "ping".equals(v) || "get".equals(v) || "tell".equals(v) || "hear".equals(v) || "precond".equals(line)
                    || line.startsWith("facts 1 cp ") || line.startsWith("bye cp ");
        }
        return false;
    }

    /**
     * The learned state and the preconditioning journal (PrecondLoop), one file
     * each in dir, written whole (a temporary file synced, then renamed over it); dir
     * null: in memory only (the host test).
     */
    static final class State {
        static final java.util.List<String> KEYS =
                java.util.Arrays.asList("capacity_wh", "road_scale", "charge_curve", "dc_curve", "consumption");
        /** told and heard, never written to a file */
        static final java.util.List<String> LIVE_KEYS = java.util.Arrays.asList("carplay");
        static final int MAX = 600;
        static final String JOURNAL = "precond.journal";
        private static final java.util.regex.Pattern VALUE = java.util.regex.Pattern.compile("[0-9eE.:;+\\- ]{1," + MAX + "}");

        final java.io.File dir;
        private final java.util.Map<String, String> mem = new java.util.HashMap<String, String>();
        private final java.util.Map<String, String> live = new java.util.HashMap<String, String>();
        private final java.util.Map<String, Long> liveAt = new java.util.HashMap<String, Long>();

        State(java.io.File dir) {
            this.dir = dir;
        }

        static boolean valid(String value) {
            return value != null && VALUE.matcher(value).matches() && value.trim().length() > 0;
        }

        synchronized String get(String key) throws java.io.IOException {
            if (dir == null) {
                return mem.get(key);
            }
            java.io.File f = new java.io.File(dir, key);
            if (!f.isFile()) {
                return null;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            try {
                String v = r.readLine();
                return valid(v) ? v : null;
            } finally {
                r.close();
            }
        }

        /** is there anything under key, a value or not? */
        synchronized boolean has(String key) {
            return dir == null ? mem.containsKey(key) : new java.io.File(dir, key).exists();
        }

        synchronized void put(String key, String value) throws java.io.IOException {
            if (dir == null) {
                mem.put(key, value);
                return;
            }
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException("can't make " + dir);
            }
            java.io.File tmp = new java.io.File(dir, key + ".tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write((value + "\n").getBytes("UTF-8"));
                out.flush();
                out.getFD().sync();
            } finally {
                out.close();
            }
            if (!tmp.renameTo(new java.io.File(dir, key))) {
                tmp.delete();
                throw new java.io.IOException("can't write " + key);
            }
        }

        synchronized void forget(String key) throws java.io.IOException {
            if (dir == null) {
                mem.remove(key);
                return;
            }
            java.io.File f = new java.io.File(dir, key);
            if (f.isFile() && !f.delete()) {
                throw new java.io.IOException("can't delete " + key);
            }
        }

        synchronized void tell(String key, String value, long now) {
            live.put(key, value);
            liveAt.put(key, now);
        }

        /** "<age in s> <value>", or null when nothing was told since the service started */
        synchronized String hear(String key, long now) {
            String v = live.get(key);
            return v == null ? null : (now - liveAt.get(key)) / 1000 + " " + v;
        }
    }

    /** One request: the answer line (tested in test/RelayTest). now: elapsedRealtime, which runs on while the unit sleeps */
    static String answer(State state, PrecondLoop loop, String line, long now) {
        String[] w = line.split("\\s+");
        try {
            if ("ping".equals(line)) {
                return "ok";
            }
            String a = loop.answer(line, now);
            if (a == null) {
                a = stateAnswer(state, line, w, now);
            }
            return a != null ? a : "err unknown request";
        } catch (Exception e) {
            return "err " + e.getMessage();
        }
    }

    /** get, put, forget, journal, tell and hear (State): the answer, or null for any other request */
    static String stateAnswer(State state, String line, String[] w, long now) throws Exception {
        String v = w[0];
        if ("journal".equals(v)) {
            return w.length == 1 ? (PrecondLoop.held(precondJournal(state).get()) ? "ok 1" : "ok 0")
                    : "err the journal is only read";
        }
        if ("tell".equals(v) || "hear".equals(v)) {
            return liveAnswer(state, line, w, now);
        }
        if (!"get".equals(v) && !"put".equals(v) && !"forget".equals(v)) {
            return null;
        }
        if (w.length < 2 || !State.KEYS.contains(w[1])) {
            return "err unknown key " + (w.length < 2 ? "" : w[1]);
        }
        if ("get".equals(v) && w.length == 2) {
            String s = state.get(w[1]);
            return "ok " + (s == null ? "-" : s);
        }
        if ("forget".equals(v) && w.length == 2) {
            state.forget(w[1]);
            return "ok";
        }
        if ("put".equals(v) && w.length > 2) {
            String value = line.substring(line.indexOf(w[1]) + w[1].length()).trim();
            if (!State.valid(value)) {
                return "err bad value for " + w[1];
            }
            state.put(w[1], value);
            return "ok";
        }
        return "err " + v + " " + w[1] + ": wrong number of values";
    }

    /** tell and hear (State.LIVE_KEYS) */
    static String liveAnswer(State state, String line, String[] w, long now) {
        if (w.length < 2 || !State.LIVE_KEYS.contains(w[1])) {
            return "err unknown key " + (w.length < 2 ? "" : w[1]);
        }
        if ("hear".equals(w[0]) && w.length == 2) {
            String s = state.hear(w[1], now);
            return "ok " + (s == null ? "-" : s);
        }
        if ("tell".equals(w[0]) && w.length > 2) {
            String value = line.substring(line.indexOf(w[1]) + w[1].length()).trim();
            if (!State.valid(value)) {
                return "err bad value for " + w[1];
            }
            state.tell(w[1], value, now);
            return "ok";
        }
        return "err " + w[0] + " " + w[1] + ": wrong number of values";
    }

    /** an app's uid from /data/system/packages.list (readable by system), -1 if not found */
    static int uidOf(String pkg) {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/data/system/packages.list"));
            try {
                String l;
                while ((l = r.readLine()) != null) {
                    String[] w = l.split(" ");
                    if (w.length > 1 && pkg.equals(w[0])) {
                        return Integer.parseInt(w[1]);
                    }
                }
            } finally {
                r.close();
            }
        } catch (Exception e) {
            log("packages.list: " + e);
        }
        return -1;
    }

    /** to the service's log (HMG-API keeps its output: hmgapid service-log relay) */
    static void log(String s) {
        System.out.println(s);
    }
}
