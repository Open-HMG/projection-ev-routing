package com.google.android.projection.protocol;

import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automatic preconditioning in the relay service: one PrecondCore for both phones
 * (docs/PRECONDITIONING.md). answer() is for the service's accept thread and never waits:
 * it checks a line, queues it and answers with the last published status. One thread of its
 * own (start) does the rest, and alone talks to HMG-API: it feeds the lines to PrecondHub
 * and ticks it.
 *
 * If that thread dies the whole service ends (exit): HMG-API starts it again, and it cancels
 * what the journal says may be running (begin).
 *
 * The journal, one line written before the first command of a request goes out:
 *   &lt;1|0&gt; &lt;route&gt;:&lt;starts|-&gt;:&lt;done|-&gt;[;...]    route: &lt;1 aa|2 cp&gt; &lt;sid&gt; &lt;rt&gt;
 * 1: a request may be running, for the first route named. 0: none. The routes are the last
 * ones that had a start, with how many and the key of the stop each is done with. After a
 * restart they go on from there, but for the one that may have been running: how that went
 * isn't known, so it gets no other start, and has "-" for its starts from then on. A plain
 * "1" (0.9.0-beta.2) only cancels.
 */
public final class PrecondLoop {
    /** HMG-API, as this service may use it (hmgapi.client.HmgApi) */
    public interface Api {
        /** "ok ..."; throws with HMG-API's text for anything else */
        String command(String name, String... args) throws Exception;

        Map<String, String> vehicle(String... names) throws Exception;

        /**
         * What the owner has saved of the mod's settings, as text. A setting never saved isn't
         * there, nor are any before the first save: HMG-API's setting-get hands over the saved
         * file, without the defaults (only the hooks in the apps get those). So whoever reads
         * one here takes a missing one as its default in settings.json.
         */
        Map<String, String> settings() throws Exception;
    }

    /** where the journal line is kept; put(null) removes it. get(): null for none, "1" for one that's damaged */
    public interface Store {
        String get() throws Exception;

        void put(String line) throws Exception;
    }

    static final int QUEUE_MAX = 64;
    static final long SETTINGS_MS = 10 * 1000L;
    /** a cancel the core gave up on (HMG-API didn't answer) is tried again after this */
    static final long RECOVER_MS = 60 * 1000L;
    static final int ROUTES_NAMED = 4;
    private static final Pattern ROUTE = Pattern.compile("([12] [0-9]{1,20} [0-9]{1,10})(?::([0-9]{1,3}|-):([0-9]{1,10}|-))?");
    private static final Pattern BYE = Pattern.compile("bye (aa|cp) ([0-9]{1,20})");

    /** a line from a phone's half; facts null: bye */
    private static final class Item {
        final PrecondFacts facts;
        final String src, sid;
        final long at;

        Item(PrecondFacts facts, String src, String sid, long at) {
            this.facts = facts;
            this.src = src;
            this.sid = sid;
            this.at = at;
        }

        /** what a dropped line must not take with it: whose route it is, and whether it guides */
        String guidance() {
            return facts.sid + ' ' + facts.rt + ' ' + facts.guide;
        }
    }

    private final Api api;
    private final Store store;
    private final PrecondCore.Logger log;
    private final boolean egmp;
    private final PrecondCore core;
    private final PrecondHub hub;
    private final RelayVehicle.Owned owned;
    private final Runnable exit;

    // the queue, and what answer() reads
    private final LinkedList<Item> queue = new LinkedList<Item>();
    private volatile String status = "";
    private volatile String owner = "";
    private volatile String noticeRoute = "";
    private String noticeTold = "";   // accept thread

    // the core thread's
    private Map<String, String> settings;   // null: never read yet
    private long settingsAt;
    private boolean settingsLogged;
    private final Map<String, String> lastRoute = new HashMap<String, String>();
    private final List<String> started = new ArrayList<String>();   // the last one first
    private boolean journalHeld;
    /** it couldn't be read: what the routes have used up isn't known, so no start until the next restart */
    private boolean journalLost;
    private long recoverAt;
    private long nextTick;
    private boolean ticking;

    /**
     * mod: this mod's id as HMG-API names a holder; product: ro.build.product; ownedFile: the
     * file that says a request may be ours; exit: ends the service.
     */
    public PrecondLoop(Api api, Store store, File ownedFile, String mod, String product, final PrecondCore.Logger log, Runnable exit) {
        this.api = api;
        this.store = store;
        this.log = log;
        this.exit = exit;
        egmp = PrecondCars.egmp(product);
        owned = new RelayVehicle.Owned(ownedFile, log);
        core = new PrecondCore(new RelayVehicle(api, mod, owned, new RelayVehicle.Permission() {
            @Override
            public boolean mayStart() {
                return settings != null && starts(hub.owner()) && !hub.isBlocked(hub.route());
            }
        }), new RouteJournal(), new PrecondCore.Logger() {
            @Override
            public void log(String msg) {
                String tag = hub == null ? "" : hub.tag();
                log.log(tag.length() == 0 ? msg : "[" + tag + "] " + msg);
            }
        });
        hub = new PrecondHub(core, new PrecondHub.Policy() {
            @Override
            public boolean starts(String src) {
                return PrecondLoop.this.starts(src);
            }
        }, log);
        status = hub.status();
    }

    // ---- the accept thread -----------------------------------------------------------

    /** The answer to "facts ...", "bye ..." and "precond"; null for any other request. */
    public String answer(String line, long now) {
        if ("precond".equals(line)) {
            return status + " 0";
        }
        if (line.startsWith("bye ") || "bye".equals(line)) {
            Matcher m = BYE.matcher(line);
            if (!m.matches()) {
                return "err bad bye";
            }
            add(new Item(null, m.group(1), m.group(2), now));
            return "ok";
        }
        if (!line.startsWith("facts ") && !"facts".equals(line)) {
            return null;
        }
        PrecondFacts f;
        try {
            f = PrecondFacts.parse(line);
        } catch (IllegalArgumentException e) {
            return "err bad facts";
        }
        add(new Item(f, f.src, f.sid, now));
        // the notice is for the half whose route it is, once
        String n = noticeRoute;
        boolean notice = n.length() > 0 && !n.equals(noticeTold) && f.src.equals(owner);
        if (notice) {
            noticeTold = n;
        }
        return status + (notice ? " 1" : " 0");
    }

    private void add(Item i) {
        synchronized (queue) {
            if (queue.size() >= QUEUE_MAX) {
                drop();
            }
            queue.add(i);
            queue.notifyAll();
        }
    }

    /** Makes room: the oldest line that only repeats its phone's guidance; else the oldest. */
    private void drop() {
        Map<String, String> before = new HashMap<String, String>();
        for (Iterator<Item> it = queue.iterator(); it.hasNext();) {
            Item i = it.next();
            if (i.facts != null && i.guidance().equals(before.get(i.src))) {
                it.remove();
                return;
            }
            before.put(i.src, i.facts == null ? "" : i.guidance());
        }
        queue.removeFirst();
    }

    int queued() {
        synchronized (queue) {
            return queue.size();
        }
    }

    // ---- the core thread ---------------------------------------------------------------

    /** Starts the core's thread. */
    public Thread start() {
        Thread t = new Thread("EvPrecond") {
            @Override
            public void run() {
                try {
                    begin(SystemClock.elapsedRealtime());
                    while (true) {
                        await(waitMs(SystemClock.elapsedRealtime()));
                        step(SystemClock.elapsedRealtime());
                    }
                } catch (Throwable e) {
                    log.log("preconditioning stopped, the service restarts: " + e);
                } finally {
                    exit.run();
                }
            }
        };
        t.setDaemon(true);   // the accept loop ending ends the service too
        t.start();
        return t;
    }

    private void await(long ms) throws InterruptedException {
        synchronized (queue) {
            if (queue.isEmpty() && ms > 0) {
                queue.wait(ms == Long.MAX_VALUE ? 0 : ms);
            }
        }
    }

    /** Service start: what an earlier process may have left running is cancelled, never started. */
    void begin(long now) {
        try {
            String line = store.get();
            boolean running = mayRun(line);
            for (Past p : routes(line)) {
                if (p.starts < 0 || running && started.isEmpty()) {
                    hub.block(p.route);
                } else {
                    core.restore(p.route, p.starts, p.done);
                }
                started.add(p.route);
            }
        } catch (Exception e) {
            journalLost = true;
            log.log("journal unreadable, no automatic start: " + e);
        }
        readSettings(now);
        recoverAt = now;
        core.recover(now);
        publish();
    }

    /** Handles what's queued, and ticks when it's time. */
    void step(long now) {
        while (true) {
            Item i;
            synchronized (queue) {
                i = queue.poll();
            }
            if (i == null) {
                break;
            }
            handle(i, now);
        }
        if (!active()) {
            ticking = false;
        } else if (!ticking) {
            ticking = true;
            nextTick = now + PrecondCore.REFRESH_MS;
        } else if (now >= nextTick) {
            nextTick = now + PrecondCore.REFRESH_MS;
            tick(now);
        }
        publish();
    }

    private void handle(Item i, long now) {
        if (i.facts == null) {
            hub.bye(i.src, i.sid, now);
            return;
        }
        String route = i.sid + ' ' + i.facts.rt;
        if (i.facts.guide != PrecondFacts.ENDED && !route.equals(lastRoute.get(i.src))) {
            lastRoute.put(i.src, route);
            readSettings(now);
        }
        hub.onFacts(i.facts, i.at, now);
    }

    private void tick(long now) {
        if (settings == null || now - settingsAt >= SETTINGS_MS) {
            readSettings(now);
        }
        if (journalHeld && !core.holding() && now - recoverAt >= RECOVER_MS) {
            recoverAt = now;
            core.recover(now);
        }
        hub.tick(now);
    }

    private boolean active() {
        return hub.busy() || journalHeld;
    }

    /** until step() has something to do; Long.MAX_VALUE: only when a line comes */
    long waitMs(long now) {
        if (!active()) {
            return Long.MAX_VALUE;
        }
        return ticking ? Math.max(1, nextTick - now) : 1;
    }

    private void publish() {
        status = hub.status();
        owner = hub.owner();
        noticeRoute = hub.notice() ? hub.route() : "";
    }

    // ---- settings ------------------------------------------------------------------------

    private void readSettings(long now) {
        settingsAt = now;
        try {
            Map<String, String> s = api.settings();
            if (!s.equals(settings)) {
                settings = s;
                core.setConfig(config(s), now);
            }
            settingsLogged = false;
        } catch (Exception e) {
            if (!settingsLogged) {
                settingsLogged = true;
                log.log("settings not readable" + (settings == null ? ", no automatic start until they are: " : ", the last ones stay: ") + e);
            }
        }
        hub.setHold(journalLost ? "journal" : settings == null ? "settings_unreadable" : "");
    }

    /** the thresholds (defaults where unset; PrecondCore clamps) */
    static PrecondCore.Config config(Map<String, String> s) {
        PrecondCore.Config d = PrecondCore.DEFAULT_CONFIG;
        return new PrecondCore.Config(
                number(s, "precond_min_kw", d.minDcKw),
                number(s, "precond_window_min", d.windowSeconds / 60) * 60,
                number(s, "precond_arrival_m", d.arrivalMeters),
                number(s, "precond_max_starts", d.maxStartsPerRoute));
    }

    private static int number(Map<String, String> s, String key, int or) {
        try {
            return (int) Double.parseDouble(s.get(key));
        } catch (RuntimeException e) {
            return or;   // unset, or not a number
        }
    }

    /**
     * May this phone's route start preconditioning: the "preconditioning" setting (on unless
     * the owner turned it off), on the cars it was made for; for the iPhone precond_carplay
     * "on" too (never by default; "watch" only follows the route). Settings not read yet count
     * as yes: the core waits then, "settings_unreadable".
     */
    private boolean starts(String src) {
        if (!egmp) {
            return false;
        }
        Map<String, String> s = settings;
        return s == null || (!"false".equals(s.get("preconditioning"))
                && (!PrecondHub.CP.equals(src) || "on".equals(s.get("precond_carplay"))));
    }

    // ---- journal ---------------------------------------------------------------------------

    /** a route a journal line names */
    static final class Past {
        final String route;
        /** -1: not known */
        final int starts;
        /** the stop it is done with (PrecondCore.finishedStop), null none */
        final Integer done;

        Past(String route, int starts, Integer done) {
            this.route = route;
            this.starts = starts;
            this.done = done;
        }
    }

    /** the routes a journal line names; none in a plain "1" */
    static List<Past> routes(String line) {
        List<Past> out = new ArrayList<Past>();
        if (line != null && line.length() > 2) {
            for (String r : line.substring(2).split(";")) {
                Matcher m = ROUTE.matcher(r);
                if (m.matches()) {
                    boolean known = m.group(2) != null && !"-".equals(m.group(2));
                    out.add(new Past(m.group(1), known ? Integer.parseInt(m.group(2)) : -1,
                            !known || "-".equals(m.group(3)) ? null : Integer.valueOf((int) Long.parseLong(m.group(3)))));
                }
            }
        }
        return out;
    }

    /** as routes() reads it */
    private String past(String route) {
        if (hub.isBlocked(route)) {
            return route + ":-:-";
        }
        Integer done = core.finishedStop(route);
        return route + ":" + core.startsUsed(route) + ":" + (done == null ? "-" : String.valueOf(done & 0xffffffffL));
    }

    /** Does this journal line say a request may be running? */
    public static boolean held(String line) {
        return line != null && !line.startsWith("0");
    }

    /**
     * By the journal, or by the vehicle's own record, should the journal be lost: a stop goes
     * out only if HMG-API names this mod as the holder, so asking once too often is safe.
     */
    private boolean mayRun(String line) {
        return held(line) || owned.owned;
    }

    private final class RouteJournal implements PrecondCore.Journal {
        @Override
        public boolean pending() {
            try {
                journalHeld = mayRun(store.get());
            } catch (Exception e) {
                journalHeld = true;   // begin() has seen to the starts
            }
            return journalHeld;
        }

        @Override
        public void set(boolean owned) throws Exception {
            String route = hub.route();
            if (owned) {
                if (route.length() == 0) {
                    throw new IllegalStateException("no route");
                }
                started.remove(route);
                started.add(0, route);
                while (started.size() > ROUTES_NAMED) {
                    started.remove(started.size() - 1);
                }
            } else if (core.startsUsed(route) == 0 && !hub.isBlocked(route)) {
                started.remove(route);   // refused: it hasn't had one
            }
            StringBuilder b = new StringBuilder();
            for (String r : started) {
                b.append(b.length() == 0 ? "" : ";").append(past(r));
            }
            store.put(owned ? "1 " + b : b.length() == 0 ? null : "0 " + b);
            journalHeld = owned;
        }
    }
}
