package dev.egmp.aaev;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

import hmgapi.client.HmgApi;

/**
 * The mod's "relay" service (mod.json services, user system): sends the
 * battery-conditioning requests Precond makes inside GPM as HMG-API's
 * "conditioning" command, as this mod.
 *
 * HMG-API answers vehicle commands only for a mod's own service or app (it
 * knows a service by its session), never for code running inside another
 * app such as GPM. So GPM's side (Relay) connects to this service's abstract
 * socket and asks:
 *
 *   ping                      -> ok
 *   start <km> <min>          -> conditioning auto-start <km> <min>
 *   route <km> <min>          -> conditioning route <km> <min>
 *   stop                      -> conditioning stop
 *
 * and gets one line back, "ok ..." or "err ...".
 *
 * It also keeps what the mod has learned about the car, and the preconditioning
 * journal, in its own data folder (State), so that each app process of the mod
 * reads one copy: GPM's (Android Auto), where the learning runs, and the CarPlay
 * half's (com.tcc.iap2server), which can't read GPM's private files. (HMG-API's
 * publish/use only works inside one process.)
 *
 *   get <key>                 -> ok <value>, or "ok -" when there is none
 *   put <key> <value>         -> ok
 *   forget <key>              -> ok
 *   journal                   -> ok 1 / ok 0: a preconditioning request may be ours
 *   journal 1|0               -> ok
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
 *   consumption   what Apple Maps' consumption figures are adjusted by (nobody writes it yet)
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
 * Who may ask (allowed()): GPM, system and root anything; the CarPlay service
 * app only ping, get, journal (reading), tell and hear. Anyone else is refused (the peer's
 * uid is checked).
 *
 * A stop goes to HMG-API only while this mod holds the conditioning request
 * (Owned, kept in the service's data folder across restarts): HMG-API lets any
 * mod stop it, and Precond also cancels after a start that was refused because
 * someone else (Launchpad, the owner) is conditioning, which must not end
 * theirs. A route refusal naming another holder (or "not conditioning": HMG-API
 * stopped it itself) clears it too, and before a stop HMG-API's "conditioning
 * status" (after 1.0.0) is asked who holds it now: the file alone can be stale
 * after a restart, a time-out or the owner taking over. Status and stop are two
 * calls, so this narrows the window rather than closing it. HMG-API keeps the guards: one conditioning
 * state for the unit, a manual stop wins over automatic starts, everything
 * stopped when the mod is turned off, and from 1.0.0 the car's own checks before
 * a start (READY, the Battery Conditioning setting, a warm pack) and a stop when
 * the car's indicator doesn't come on in time. Its refusals go back to Precond
 * as "err", which cancels for that charging stop. An HMG-API before 1.0.0 without
 * "route" refuses it, which is answered "ok" here, since the conditioning keeps
 * running either way.
 */
public final class RelayService {
    static final String MOD = "egmp-aa-ev";
    /** this mod's id as HMG-API names a holder: MOD, or egmp-aa-ev-standalone for that build */
    static volatile String sMod = MOD;
    static final String SOCKET = "egmp-aa-ev.relay";
    static final String GPM = "com.google.android.projection.sink";
    /** the CarPlay half runs in the iAP2 service app */
    static final String CARPLAY = "com.tcc.iap2server";
    static final int SYSTEM_UID = 1000;
    static final int KM_MAX = 2046, MIN_MAX = 1022;

    private RelayService() {}

    /** "we hold the conditioning request", kept in a file (null: in memory only, the host test) */
    static final class Owned {
        final java.io.File file;
        boolean owned;

        Owned(java.io.File file) {
            this.file = file;
            owned = file != null && file.isFile();
        }

        void set(boolean o) {
            owned = o;
            if (file == null) return;
            try {
                if (o) new java.io.FileOutputStream(file).close();
                else if (file.isFile() && !file.delete()) log("can't clear " + file);
            } catch (Exception e) {
                log("can't record ownership: " + e);
            }
        }
    }

    static Owned sOwned;

    public static void main(String[] args) throws Exception {
        HmgApi api = HmgApi.connect();
        String data = System.getenv("HMGAPI_DATA");
        sOwned = new Owned(data == null ? null : new java.io.File(data, "conditioning.owned"));
        sState = new State(data == null ? null : new java.io.File(data, "state"));
        String who = api.mod();
        if (who != null && who.startsWith(MOD)) {
            sMod = who;
        }
        int gpm = uidOf(GPM);
        int carplay = uidOf(CARPLAY);
        LocalServerSocket server = new LocalServerSocket(SOCKET);
        log("relay up as " + who + " on @" + SOCKET + " (GPM uid " + gpm + ", CarPlay uid " + carplay + ")");
        while (true) {
            LocalSocket c = server.accept();
            try {
                serve(api, c, gpm, carplay);
            } catch (Throwable t) {
                log("request failed: " + t);
            } finally {
                closeAccepted(c, android.os.Build.VERSION.SDK_INT);
            }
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

    static void serve(HmgApi api, LocalSocket c, int gpm, int carplay) throws Exception {
        c.setSoTimeout(5000);
        OutputStream out = c.getOutputStream();
        Credentials cr = c.getPeerCredentials();
        int uid = cr == null ? -1 : cr.getUid();
        if (!known(uid, gpm, carplay)) {
            // refused before reading: a stranger can't hold the (one at a time) relay for the read timeout
            out.write(("err not allowed for uid " + uid + "\n").getBytes("UTF-8"));
            log("refused a request from uid " + uid);
            return;
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
        String line = in.readLine();
        line = line == null ? "" : line.trim();
        if (!allowed(line, uid, gpm, carplay)) {
            out.write(("err not allowed for uid " + uid + "\n").getBytes("UTF-8"));
            log("refused " + verb(line) + " from uid " + uid);
            return;
        }
        String answer = answer(api, sOwned, sState, line);
        if (!quiet(line)) {
            log(line + " -> " + answer);
        }
        out.write((answer + "\n").getBytes("UTF-8"));
        out.flush();
    }

    /** the request's first word */
    static String verb(String line) {
        int sp = line.indexOf(' ');
        return sp < 0 ? line : line.substring(0, sp);
    }

    /** reads aren't logged, nor what the halves tell each other: SharedState and the CarPlay half ask often */
    static boolean quiet(String line) {
        String v = verb(line);
        return "ping".equals(v) || "get".equals(v) || "journal".equals(line) || "tell".equals(v) || "hear".equals(v);
    }

    /** a uid that may ask anything at all (allowed() then checks the request): GPM, system, root, the CarPlay app */
    static boolean known(int uid, int gpm, int carplay) {
        return (uid == gpm && gpm > 0) || uid == SYSTEM_UID || uid == 0 || (uid == carplay && carplay > 0);
    }

    /**
     * May this uid make this request? GPM, system and root anything; the CarPlay
     * service app (where it has a uid of its own) only reads (ping, get, journal, hear)
     * and tells what's kept in memory (tell).
     */
    static boolean allowed(String line, int uid, int gpm, int carplay) {
        if ((uid == gpm && gpm > 0) || uid == SYSTEM_UID || uid == 0) {
            return true;
        }
        if (uid == carplay && carplay > 0) {
            String v = verb(line);
            return "ping".equals(v) || "get".equals(v) || "journal".equals(line) || "tell".equals(v) || "hear".equals(v);
        }
        return false;
    }

    /**
     * The learned state and the preconditioning journal (the class comment), one file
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

    static State sState = new State(null);

    /** One request: the answer line. Plain logic around the HMG-API calls (tested in test/RelayTest). */
    static String answer(Commands api, Owned owned, String line) {
        return answer(api, owned, sState, line);
    }

    static String answer(Commands api, Owned owned, State state, String line) {
        String[] w = line.split("\\s+");
        try {
            if ("ping".equals(w[0]) && w.length == 1) {
                return "ok";
            }
            String stored = stateAnswer(state, line, w);
            if (stored != null) {
                return stored;
            }
            if (("start".equals(w[0]) || "route".equals(w[0])) && w.length == 3) {
                int km = Integer.parseInt(w[1]);
                int min = Integer.parseInt(w[2]);
                if (km < 0 || km > KM_MAX || min < 0 || min > MIN_MAX) {
                    return "err route values out of range";
                }
                if ("start".equals(w[0])) {
                    String r = api.command("conditioning", "auto-start", w[1], w[2]);
                    if (r.startsWith("ok already conditioning") && !r.contains("(" + sMod + ")")) {
                        owned.set(false);   // another mod (or the owner) holds it: not ours to stop
                        return "err " + r.substring(3);
                    }
                    owned.set(true);
                    return r;
                }
                try {
                    return api.command("conditioning", "route", w[1], w[2]);
                } catch (Exception e) {
                    String m = String.valueOf(e.getMessage());
                    if (m.startsWith("refused: conditioning start|auto-start|stop")) {
                        return "ok kept (this HMG-API keeps its own route values)";
                    }
                    if (m.startsWith("refused: only the mod conditioning")) {
                        owned.set(false);   // not ours (any more): the owner or another mod took over
                    }
                    throw e;
                }
            }
            if ("stop".equals(w[0]) && w.length == 1) {
                if (!owned.owned) {
                    return "ok not ours to stop";
                }
                // The file can be stale (HMG-API timed it out, the owner took over, a
                // restart): ask who holds it now, where this HMG-API says.
                String now = holderNow(api);
                if (now != null && !now.equals(sMod)) {
                    owned.set(false);
                    return "ok not ours to stop" + (now.isEmpty() ? "" : " (" + now + ")");
                }
                String r = api.command("conditioning", "stop");
                owned.set(false);
                return r;
            }
            return "err unknown request";
        } catch (Exception e) {
            return "err " + e.getMessage();
        }
    }

    /** get, put, forget, journal, tell and hear (State): the answer, or null for any other request */
    static String stateAnswer(State state, String line, String[] w) throws java.io.IOException {
        String v = w[0];
        if ("journal".equals(v)) {
            if (w.length == 1) {
                return state.get(State.JOURNAL) != null ? "ok 1" : "ok 0";
            }
            if (w.length == 2 && "1".equals(w[1])) {
                state.put(State.JOURNAL, "1");
                return "ok";
            }
            if (w.length == 2 && "0".equals(w[1])) {
                state.forget(State.JOURNAL);
                return "ok";
            }
            return "err journal, journal 1 or journal 0";
        }
        if ("tell".equals(v) || "hear".equals(v)) {
            return liveAnswer(state, line, w, android.os.SystemClock.elapsedRealtime());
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

    /** tell and hear (State.LIVE_KEYS); now: elapsedRealtime, which runs on while the unit sleeps */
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

    private static final java.util.regex.Pattern STATUS =
            java.util.regex.Pattern.compile("ok ([a-z_]+)(?: \\(([^()]+)\\))?");

    /**
     * Who holds a running conditioning request, by HMG-API's "conditioning status"
     * ("ok active (egmp-aa-ev)"): its mod id, "" when none is running (off, stopping,
     * ended, timed out), null when this HMG-API can't say (1.0.0 has no status).
     */
    static String holderNow(Commands api) {
        String s;
        try {
            s = api.command("conditioning", "status");
        } catch (Exception e) {
            return null;
        }
        java.util.regex.Matcher m = STATUS.matcher(s == null ? "" : s.trim());
        if (!m.matches()) {
            return null;
        }
        String state = m.group(1);
        boolean running = "requested".equals(state) || "waiting".equals(state) || "active".equals(state);
        return running && m.group(2) != null ? m.group(2) : "";
    }

    static String answer(final HmgApi api, Owned owned, State state, String line) {
        return answer(new Commands() {
            @Override
            public String command(String name, String... a) throws Exception {
                return api.command(name, a);
            }
        }, owned, state, line);
    }

    /** HMG-API's command call, behind an interface for the host test. */
    interface Commands {
        String command(String name, String... args) throws Exception;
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
