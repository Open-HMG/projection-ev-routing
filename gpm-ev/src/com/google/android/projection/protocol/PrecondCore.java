package com.google.android.projection.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decision logic for automatic battery preconditioning (docs/PRECONDITIONING.md).
 *
 * Pure Java: the car (binder), the ownership journal and the log are behind
 * interfaces so the host test drives it with fakes. Not thread-safe: Precond
 * calls every method from its single handler thread. Getter fields are
 * volatile so other threads (a logger) can read them.
 *
 * Command profile and safety rules are the manual Launchpad app's
 * (gen5w-preconditioning PreconditioningProfile / PreconditioningController):
 *   Start    = HEV 65(km), 66(min), sleep 10 ms, 62(2,3), sleep 130 ms
 *   Maintain = HEV 65(km), 66(min) every 5 s; 62 is never resent
 *   Cancel   = HEV 65(2047), 66(1023), 62(0,0), sleep 130 ms (all attempted)
 *   Start only with setting enabled (HEV flag 94 == 2), READY (flag 44 == 1)
 *   and the BCM indicator (txn 109) Off; ownership journalled before the
 *   first command; a recovered journal only ever cancels; READY lost /
 *   setting disabled / Active->Off / status unreadable for 5 min cancels.
 *   No "no Active after N min" cancel: the BMS times the heating itself.
 */
public final class PrecondCore {

    /** Car access. Implementations must refuse anything outside the profile. */
    public interface Vehicle {
        /** Framework fingerprint (odex SHA-256) + service descriptors verified. */
        boolean compatible();

        int readEnabled() throws Exception;    // HEV txn 3 flag 94: 2 = enabled

        int readReady() throws Exception;      // HEV txn 3 flag 44: 1 = READY

        int readIndicator() throws Exception;  // BCM txn 109: 0 Off, 1 Active

        void write(int transaction, int[] values) throws Exception;

        void pause(long ms);
    }

    /** Persistent "we may own a request" flag. */
    public interface Journal {
        boolean pending() throws Exception;

        void set(boolean owned) throws Exception;
    }

    public interface Logger {
        void log(String msg);
    }

    /**
     * Whether automatic starts are wanted (the HMG-API mod's "preconditioning" setting, on an
     * E-GMP car). Asked at every step, so a change counts within one. Off, the core still
     * reads the route, for the charger's power (ChargeLearn, the EV log): it never starts,
     * and cancels a request it owns.
     */
    public interface Switch {
        boolean on();
    }

    /**
     * From Vehicle.write on a Start: the request was refused and nothing was sent. The core
     * lets go without a Cancel, doesn't count the start, and tries again after retryMs.
     * (HMG-API build only, as Lost: the NEMESIS build's vehicle throws neither.)
     */
    static final class Refused extends Exception {
        final String code;    // for waitCode()
        final long retryMs;

        Refused(String code, String why, long retryMs) {
            super(why);
            this.code = code;
            this.retryMs = retryMs;
        }
    }

    /**
     * From Vehicle.write on new route values: the request isn't ours any more (stopped by
     * hand, timed out, taken over). The core lets go, is done with this stop, sends nothing.
     */
    static final class Lost extends Exception {
        Lost(String why) {
            super(why);
        }
    }

    /** A message for the driver on the head unit's screen (the car's own toast). */
    public interface Notice {
        void show(String text);
    }

    /**
     * Shown once per route when a start is held back only because the car's own
     * Battery conditioning EV setting is off: the owner can't see that anywhere else
     * (issue #43: the setting had been turned off, and every charger leg waited).
     * Only the HMG-API build sets a Notice: it has its own "preconditioning" switch,
     * while in the NEMESIS build the car's setting is the documented off switch.
     */
    public static final String SETTING_OFF_NOTICE =
            "No battery preconditioning for this charger: Battery conditioning is off in the car's EV settings.";

    // ---- states (int so a logger can read them cheaply) --------------------
    public static final int ST_OFF = 0;         // automatic starts off (Switch): route data only
    public static final int ST_IDLE = 1;        // no DC charger target
    public static final int ST_WAITING = 2;     // target, conditions not met
    public static final int ST_REQUESTED = 3;   // Start sent, not Active yet
    public static final int ST_ACTIVE = 4;      // Start sent, car reports Active
    public static final int ST_CANCELLING = 5;  // Cancel sent, waiting for Off
    public static final int ST_DONE = 6;        // finished for this target
    public static final int ST_HANDS_OFF = 7;   // Active, not started by us
    public static final int ST_ERROR = 8;       // incompatible / journal broken

    private static final String[] STATE_NAMES = {
        "OFF", "IDLE", "WAITING", "REQUESTED", "ACTIVE", "CANCELLING", "DONE",
        "HANDS_OFF", "ERROR",
    };

    public static String stateName(int s) {
        return s >= 0 && s < STATE_NAMES.length ? STATE_NAMES[s] : "?";
    }

    // ---- constants ----------------------------------------------------------
    public static final long REFRESH_MS = 5000;
    /**
     * Cancel when the car's status (READY, setting, indicator) can't be read
     * for this long. There is no "no Active" timeout: the BMS times the
     * heating itself from the distance/time we keep sending, so a request
     * for a charger 30-60 min away legitimately stays pending for a while.
     */
    public static final long STATUS_TIMEOUT_MS = 5 * 60 * 1000L;
    public static final int WINDOW_SECONDS = 60 * 60;
    public static final int ARRIVAL_METERS = 200;
    /** Precondition for charging stops strictly above this power. */
    public static final int MIN_DC_KW = 50;
    public static final int MAX_STARTS_PER_ROUTE = 3;
    /** After Cancel, wait this long for the indicator to read Off. */
    public static final long CANCEL_CONFIRM_MS = 60 * 1000L;
    public static final int CANCEL_RETRIES = 12;

    /**
     * The thresholds an owner may change (the HMG-API mod's settings); the
     * constants above are the defaults, and what the NEMESIS build always uses.
     * Immutable: a change is a new Config. Out-of-range values are clamped.
     */
    public static final class Config {
        public static final int KW_MAX = 400;
        public static final int WINDOW_MIN_S = 5 * 60, WINDOW_MAX_S = 180 * 60;
        public static final int ARRIVAL_MIN_M = 50, ARRIVAL_MAX_M = 2000;
        public static final int STARTS_MIN = 1, STARTS_MAX = 10;

        /** precondition for charging stops strictly above this power */
        public final int minDcKw;
        /** start once the charging stop is at most this far away in time */
        public final int windowSeconds;
        /** closer than this to the stop is "arrived": cancel, no start */
        public final int arrivalMeters;
        /** at most this many starts per route */
        public final int maxStartsPerRoute;

        public Config(int minDcKw, int windowSeconds, int arrivalMeters, int maxStartsPerRoute) {
            this.minDcKw = clamp(minDcKw, 0, KW_MAX);
            this.windowSeconds = clamp(windowSeconds, WINDOW_MIN_S, WINDOW_MAX_S);
            this.arrivalMeters = clamp(arrivalMeters, ARRIVAL_MIN_M, ARRIVAL_MAX_M);
            this.maxStartsPerRoute = clamp(maxStartsPerRoute, STARTS_MIN, STARTS_MAX);
        }

        static int clamp(int v, int lo, int hi) {
            return v < lo ? lo : (v > hi ? hi : v);
        }

        @Override
        public String toString() {
            return "chargers > " + minDcKw + " kW, start within " + windowSeconds / 60
                    + " min, arrived at " + arrivalMeters + " m, " + maxStartsPerRoute
                    + " start(s) per route";
        }
    }

    public static final Config DEFAULT_CONFIG =
            new Config(MIN_DC_KW, WINDOW_SECONDS, ARRIVAL_METERS, MAX_STARTS_PER_ROUTE);

    static final int TX_STATION = 62;
    static final int TX_ROUTE_KM = 65;
    static final int TX_REMAIN_MIN = 66;
    static final int KM_INVALID = 2047;
    static final int MIN_INVALID = 1023;
    static final int KM_MAX = 2046;
    static final int MIN_MAX = 1022;

    private final Vehicle vehicle;
    private final Journal journal;
    private final Logger logger;

    // nav data
    private boolean navActive;
    private List<NavProto.Destination> dests =
            Collections.<NavProto.Destination>emptyList();
    private List<NavProto.Remaining> rem =
            Collections.<NavProto.Remaining>emptyList();
    private String lastDestSummary = "";

    // target
    private NavProto.Destination target;
    private int targetKw = -1;
    private int targetId;
    private boolean latched;
    private int latchedId;
    private int startsThisRoute;

    // ownership
    private boolean owned;
    private boolean activeSeen;
    private long startedAt;
    private long nextMaintain;
    private boolean cancelling;
    private boolean cancelPending;
    private int cancelTries;
    private long cancelAt;
    private boolean journalBroken;
    private long lastStatusOk;
    private String waitReason = "";
    /** why the last start attempt waited, as a short code for the EV log (see waitCode()); "" none */
    private String waitCode = "";
    private Notice notice;
    /** SETTING_OFF_NOTICE shown on this route */
    private boolean settingNoticeShown;

    // published for other threads
    private volatile int pubState = ST_OFF;
    private volatile boolean pubNavActive;
    private volatile int pubMeters = -1;
    private volatile int pubSeconds = -1;
    private volatile boolean pubIsCharger;
    private volatile int pubKw = -1;
    private volatile int pubDepWh = -1;
    private volatile int pubChgS = -1;
    private volatile String pubWait = "";

    private Config config = DEFAULT_CONFIG;
    private Switch starts;

    // routes by name (onRoute; the HMG-API build's relay service, which follows two phones)
    /** what a route has used up; kept for the last few, since a route can pause and come back */
    private static final class Used {
        int starts;
        boolean latched;
        int latchedId;
        boolean noticed;
    }

    private static final int ROUTES_KEPT = 8;
    private String route = "";
    private final Map<String, Used> used = new LinkedHashMap<String, Used>();
    /** why no new start may go out now (a wait code), "" nothing: setHold */
    private String hold = "";
    /** the last start's refusal; no start before retryAt */
    private Refused refused;
    private long retryAt;

    public PrecondCore(Vehicle vehicle, Journal journal, Logger logger) {
        this.vehicle = vehicle;
        this.journal = journal;
        this.logger = logger;
    }

    /** Where SETTING_OFF_NOTICE goes (null: nowhere). Same thread as the rest. */
    public void setNotice(Notice n) {
        notice = n;
    }

    /** Whether to start by itself (null: always, as the NEMESIS build). Same thread as the rest. */
    public void setSwitch(Switch s) {
        starts = s;
    }

    /** a switch that can't say is off: nothing is started on a guess */
    private boolean startsOn() {
        if (starts == null) {
            return true;
        }
        try {
            return starts.on();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Config config() {
        return config;
    }

    /**
     * New thresholds (same thread as the rest). The charging stop is picked
     * again at once, so a new minimum power takes effect on the current route.
     */
    public void setConfig(Config c, long now) {
        Config next = c == null ? DEFAULT_CONFIG : c;
        if (next.toString().equals(config.toString())) {
            return;
        }
        config = next;
        logger.log("settings: " + next);
        waitReason = "";
        waitCode = "";
        pickTarget(now);
        publish();
    }

    // ---- getters (any thread) -------------------------------------------------
    public int state() {
        return pubState;
    }

    public boolean navActive() {
        return pubNavActive;
    }

    public int remainingMeters() {
        return pubMeters;
    }

    public int remainingSeconds() {
        return pubSeconds;
    }

    public boolean isCharger() {
        return pubIsCharger;
    }

    public int chargerKw() {
        return pubKw;
    }

    /** Maps' planned energy on leaving that charging stop, Wh; -1 unknown. */
    public int chargerDepartureWh() {
        return pubDepWh;
    }

    /** Maps' planned charging time at that stop, s; -1 unknown or none. */
    public int chargerChargeSeconds() {
        return pubChgS;
    }

    /**
     * Why preconditioning is waiting, as a short code for the EV log; "" when it isn't
     * (states other than WAITING, HANDS_OFF and ERROR) or no start was tried yet:
     * no_distance, at_charger, too_far, start_limit, journal, status_unreadable,
     * hands_off, setting_off:<value>, not_ready:<value>, indicator:<value>, not_verified;
     * in the HMG-API build also setHold's codes and Refused's (docs/PRECONDITIONING.md).
     */
    public String waitCode() {
        return pubWait;
    }

    /** Needs periodic tick(): guiding, owning a request or cancelling. */
    public boolean busy() {
        return navActive || owned || cancelling;
    }

    /** A request is ours, or its Cancel isn't confirmed yet. */
    boolean holding() {
        return owned || cancelling;
    }

    /** starts sent on that route (onRoute's name), as far as it's still kept */
    int startsUsed(String id) {
        Used u = used.get(id);
        return id.equals(route) ? startsThisRoute : u == null ? 0 : u.starts;
    }

    /** the stop that route is done with, as restore() takes it; null none */
    Integer finishedStop(String id) {
        Used u = used.get(id);
        if (id.equals(route)) {
            return latched ? Integer.valueOf(latchedId) : null;
        }
        return u != null && u.latched ? Integer.valueOf(u.latchedId) : null;
    }

    // ---- inputs (handler thread) ----------------------------------------------

    /**
     * Names the route the next inputs belong to. A new one has all its starts, no finished
     * stop and no notice shown; one that was paused (pauseRoute) keeps what it had used.
     */
    void onRoute(String id, long now) {
        if (id.equals(route)) {
            return;
        }
        Used u = new Used();
        u.starts = startsThisRoute;
        u.latched = latched;
        u.latchedId = latchedId;
        u.noticed = settingNoticeShown;
        used.remove(route);
        if (route.length() > 0) {
            used.put(route, u);
        }
        if (used.size() > ROUTES_KEPT) {
            used.remove(used.keySet().iterator().next());
        }
        u = used.get(id);
        if (u == null) {
            u = new Used();
        }
        route = id;
        startsThisRoute = u.starts;
        latched = u.latched;
        latchedId = u.latchedId;
        settingNoticeShown = u.noticed;
        refused = null;
    }

    /** What a route had used up before the process started, for onRoute: finishedStop null none. */
    void restore(String id, int starts, Integer finishedStop) {
        Used u = new Used();
        u.starts = starts;
        u.latched = finishedStop != null;
        u.latchedId = u.latched ? finishedStop.intValue() : 0;
        used.put(id, u);
    }

    /**
     * The route is over, or its phone went quiet: cancels like the route's end, but what it
     * has used up stays with its name (onRoute), should it come back.
     */
    void pauseRoute(String why, long now) {
        int n = startsThisRoute, id = latchedId;
        boolean l = latched, shown = settingNoticeShown;
        if (navActive) {
            logger.log("nav inactive: " + why);
        }
        navActive = false;
        endRoute(why, now);
        startsThisRoute = n;
        latched = l;
        latchedId = id;
        settingNoticeShown = shown;
        publish();
    }

    /** No new start while code isn't "" (it is the wait code then); a request that runs goes on. */
    void setHold(String code) {
        hold = code;
    }

    /**
     * Process start: a journal left by an earlier process means a request
     * may still be live in the car. Cancel it; never Start from here.
     */
    public void recover(long now) {
        boolean pending;
        try {
            pending = journal.pending();
        } catch (Exception e) {
            journalBroken = true;
            logger.log("journal unreadable, automatic start disabled: " + e);
            publish();
            return;
        }
        if (pending) {
            logger.log("stale ownership journal: cancelling (no start)");
            owned = true;
            startedAt = now;
            lastStatusOk = now;
            cancel("recovery", now);
        }
        publish();
    }

    /** AA NavigationState: 1 ACTIVE, 3 REROUTING count as guiding. */
    public void onNavStatus(int status, long now) {
        boolean active = status == 1 || status == 3;
        if (active == navActive) {
            return;
        }
        navActive = active;
        logger.log("nav " + (active ? "active" : "inactive") + " (" + status + ")");
        if (!active) {
            endRoute("route ended", now);
        }
        publish();
    }

    public void onDestinations(List<NavProto.Destination> d, long now) {
        if (d.isEmpty()) {
            return;  // no destination info in this update: keep the last one
        }
        dests = d;
        String sum = summary(d);
        if (!sum.equals(lastDestSummary)) {
            lastDestSummary = sum;
            logger.log("dests " + sum);
        }
        pickTarget(now);
        publish();
    }

    public void onRemaining(List<NavProto.Remaining> r, long now) {
        if (r.isEmpty()) {
            return;
        }
        rem = r;
        if (owned && target != null) {
            NavProto.Remaining t = remainingFor(target);
            if (t != null && t.meters >= 0 && t.meters < config.arrivalMeters) {
                cancelAndLatch("arrived", now);
            }
        }
        publish();
    }

    /** The route names no stop now, unlike onDestinations' empty list, which is no news. */
    void noStops(long now) {
        dests = Collections.<NavProto.Destination>emptyList();
        rem = Collections.<NavProto.Remaining>emptyList();
        lastDestSummary = "";
        pickTarget(now);
        publish();
    }

    /** The distances aren't known now, unlike onRemaining's empty list: no start until they are. */
    void noDistances() {
        rem = Collections.<NavProto.Remaining>emptyList();
        publish();
    }

    /** AA session end / GPM shutdown. */
    public void stop(long now) {
        navActive = false;
        endRoute("session end", now);
        publish();
    }

    /** Periodic (REFRESH_MS) evaluation. */
    public void tick(long now) {
        try {
            tickInner(now);
        } finally {
            publish();
        }
    }

    // ---- logic ----------------------------------------------------------------

    private void tickInner(long now) {
        if (cancelling) {
            finishCancel(now);
            return;
        }
        if (!startsOn()) {
            waitReason = "";
            waitCode = "";
            cancel("automatic preconditioning switched off", now);   // only if one is ours
            return;
        }
        if (owned) {
            tickOwned(now);
            return;
        }
        if (!navActive || target == null) {
            return;
        }
        if (latched && latchedId == targetId) {
            return;
        }
        tryStart(now);
    }

    private void tickOwned(long now) {
        if (!navActive || target == null) {
            cancel(!navActive ? "route ended" : "target gone", now);
            return;
        }
        NavProto.Remaining r = remainingFor(target);
        if (r != null && r.meters >= 0 && r.meters < config.arrivalMeters) {
            cancelAndLatch("arrived", now);
            return;
        }
        int enabled, ready, indicator;
        try {
            enabled = vehicle.readEnabled();
            ready = vehicle.readReady();
            indicator = vehicle.readIndicator();
        } catch (Exception e) {
            // Never hold a request we can't see: unreadable status for
            // STATUS_TIMEOUT_MS cancels it.
            if (now - lastStatusOk >= STATUS_TIMEOUT_MS) {
                cancelAndLatch("car status unreadable for 5 min", now);
            }
            return;
        }
        lastStatusOk = now;
        if (indicator == 1 && !activeSeen) {
            activeSeen = true;
            logger.log("car reports conditioning Active after "
                    + (now - startedAt) / 1000 + " s, " + km(r == null ? -1 : r.meters)
                    + " km / " + minutes(r == null ? -1 : r.seconds) + " min to go");
        }
        if (ready == 0) {
            cancelAndLatch("not READY", now);
            return;
        }
        if (enabled == 1) {
            cancelAndLatch("setting disabled", now);
            return;
        }
        if (activeSeen && indicator == 0) {
            cancelAndLatch("car ended conditioning", now);
            return;
        }
        // on a named route (onRoute) unknown values aren't sent, since they would read as 0 km or
        // 0 min: HMG-API goes on with the last ones. The NEMESIS build sends as it always has.
        boolean known = r != null && r.meters >= 0 && r.seconds >= 0;
        if (now >= nextMaintain && r != null && (known || route.length() == 0)) {
            try {
                metadata(km(r.meters), minutes(r.seconds));
                nextMaintain = now + REFRESH_MS;
            } catch (Lost e) {
                logger.log("no longer ours: " + e.getMessage());
                latched = true;
                latchedId = targetId;
                letGo();
            } catch (Exception e) {
                logger.log("maintain failed: " + e);
            }
        }
    }

    private void tryStart(long now) {
        NavProto.Remaining r = remainingFor(target);
        if (r == null || r.meters < 0 || r.seconds < 0) {
            waiting("no_distance", "no distance for target");
            return;
        }
        if (r.meters < config.arrivalMeters) {
            waiting("at_charger", "at the charger");
            return;
        }
        if (r.seconds > config.windowSeconds) {
            waiting("too_far", "more than " + config.windowSeconds / 60 + " min away");
            return;
        }
        if (startsThisRoute >= config.maxStartsPerRoute) {
            waiting("start_limit", "start limit for this route");
            return;
        }
        if (journalBroken) {
            waiting("journal", "journal unavailable");
            return;
        }
        if (hold.length() > 0) {
            waiting(hold, hold);
            return;
        }
        if (refused != null && now < retryAt) {
            waiting(refused.code, refused.getMessage());
            return;
        }
        int enabled, ready, indicator;
        try {
            enabled = vehicle.readEnabled();
            ready = vehicle.readReady();
            indicator = vehicle.readIndicator();
        } catch (Exception e) {
            waiting("status_unreadable", "vehicle status unavailable");
            return;
        }
        if (indicator == 1) {
            waiting("hands_off", "hands off: car already Active");
            return;
        }
        if (enabled != 2) {
            waiting("setting_off:" + enabled, "battery conditioning setting not enabled (" + enabled + ")");
            // the notice only when the setting is all that's in the way: with the car not READY,
            // the indicator unknown or the interface unchecked, a start wouldn't go out anyway,
            // and the route's one notice is kept for when it would
            if (!settingNoticeShown && ready == 1 && indicator == 0 && vehicle.compatible()) {
                settingNoticeShown = true;
                if (notice != null) {
                    try {
                        notice.show(SETTING_OFF_NOTICE);
                        logger.log("notice: Battery conditioning setting is off");
                    } catch (Exception e) {
                        logger.log("notice failed: " + e);
                    }
                }
            }
            return;
        }
        if (ready != 1) {
            waiting("not_ready:" + ready, "not READY (" + ready + ")");
            return;
        }
        if (indicator != 0) {
            waiting("indicator:" + indicator, "indicator unknown (" + indicator + ")");
            return;
        }
        if (!vehicle.compatible()) {
            waiting("not_verified", "vehicle interface not the verified firmware");
            return;
        }
        try {
            journal.set(true);  // record ownership before any transmission
        } catch (Exception e) {
            journalBroken = true;
            logger.log("start not sent: journal write failed: " + e);
            return;
        }
        owned = true;
        activeSeen = false;
        startedAt = now;
        lastStatusOk = now;
        startsThisRoute++;
        int km = km(r.meters), min = minutes(r.seconds);
        logger.log("start: " + km + " km, " + min + " min, " + targetKw + " kW");
        try {
            metadata(km, min);
            vehicle.pause(10);
            try {
                vehicle.write(TX_STATION, new int[] {2, 3});
            } finally {
                vehicle.pause(130);
            }
            nextMaintain = now + REFRESH_MS;
            waitReason = "";
            waitCode = "";
        } catch (Refused e) {
            startsThisRoute--;
            refused = e;
            retryAt = now + e.retryMs;
            waiting(e.code, e.getMessage());
            letGo();
        } catch (Exception e) {
            logger.log("start failed: " + e);
            cancelAndLatch("start failed", now);
        }
    }

    /** Nothing of ours runs in the car: no Cancel, only the journal. */
    private void letGo() {
        owned = false;
        try {
            journal.set(false);
        } catch (Exception e) {
            logger.log("journal clear failed: " + e);
        }
    }

    private void waiting(String code, String why) {
        waitCode = code;
        if (!why.equals(waitReason)) {
            waitReason = why;
            logger.log("waiting: " + why);
        }
    }

    private void endRoute(String why, long now) {
        dests = Collections.<NavProto.Destination>emptyList();
        rem = Collections.<NavProto.Remaining>emptyList();
        lastDestSummary = "";
        target = null;
        targetKw = -1;
        latched = false;
        startsThisRoute = 0;
        settingNoticeShown = false;
        waitReason = "";
        waitCode = "";
        if (owned) {
            cancel(why, now);
        }
    }

    private void pickTarget(long now) {
        NavProto.Destination found = null;
        int kw = -1;
        for (NavProto.Destination d : dests) {
            if (d.hasStation && d.maxPowerKw > config.minDcKw) {
                found = d;
                kw = d.maxPowerKw;
                break;
            }
        }
        int id = found == null ? 0 : identity(found);
        boolean changed = (found == null) != (target == null)
                || (found != null && id != targetId);
        target = found;
        targetKw = kw;
        targetId = id;
        if (changed) {
            waitReason = "";
            waitCode = "";
            if (found != null) {
                logger.log("target: stop #" + found.index + ", " + kw + " kW");
            } else {
                logger.log("no DC charger target");
                if (owned) {
                    cancel("target gone", now);
                }
            }
        }
    }

    private static int identity(NavProto.Destination d) {
        return d.key != 0 ? d.key : 1000 + d.index;
    }

    private NavProto.Remaining remainingFor(NavProto.Destination d) {
        if (d == null || d.index >= rem.size()) {
            return null;
        }
        return rem.get(d.index);
    }

    private void cancelAndLatch(String why, long now) {
        if (target != null) {
            latched = true;
            latchedId = targetId;
        }
        cancel(why, now);
    }

    private void cancel(String why, long now) {
        if (!owned) {
            return;
        }
        owned = false;
        cancelling = true;
        cancelTries = 0;
        logger.log("cancel: " + why);
        sendCancel(now);
    }

    private void sendCancel(long now) {
        cancelTries++;
        try {
            Exception failure = null;
            try {
                vehicle.write(TX_ROUTE_KM, new int[] {KM_INVALID});
            } catch (Exception e) {
                failure = e;
            }
            try {
                vehicle.write(TX_REMAIN_MIN, new int[] {MIN_INVALID});
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                }
            }
            try {
                vehicle.write(TX_STATION, new int[] {0, 0});
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                }
            }
            vehicle.pause(130);
            if (failure != null) {
                throw failure;
            }
            cancelPending = false;
            cancelAt = now;
        } catch (Exception e) {
            cancelPending = true;
            logger.log("cancel failed (try " + cancelTries + "): " + e);
        }
    }

    /** CANCELLING: retry a failed Cancel, then wait for Off to drop the journal. */
    private void finishCancel(long now) {
        if (cancelPending) {
            if (cancelTries >= CANCEL_RETRIES) {
                // Leave the journal: the next GPM start cancels again.
                logger.log("cancel unconfirmed; journal kept for next start");
                cancelling = false;
                cancelPending = false;
                return;
            }
            sendCancel(now);
            return;
        }
        int indicator = -1;
        try {
            indicator = vehicle.readIndicator();
        } catch (Exception ignored) {
            // treat as unknown
        }
        boolean off = indicator == 0;
        if (!off && now - cancelAt < CANCEL_CONFIRM_MS) {
            return;
        }
        try {
            journal.set(false);
        } catch (Exception e) {
            logger.log("journal clear failed: " + e);
            return;
        }
        cancelling = false;
        logger.log(off ? "cancel confirmed: car reports Off"
                : "cancel sent; indicator not Off after 60 s, released");
    }

    private void metadata(int km, int min) throws Exception {
        vehicle.write(TX_ROUTE_KM, new int[] {km});
        vehicle.write(TX_REMAIN_MIN, new int[] {min});
    }

    static int km(int meters) {
        int v = (meters + 500) / 1000;
        return v < 0 ? 0 : (v > KM_MAX ? KM_MAX : v);
    }

    static int minutes(int seconds) {
        int v = (seconds + 30) / 60;
        return v < 0 ? 0 : (v > MIN_MAX ? MIN_MAX : v);
    }

    private static String summary(List<NavProto.Destination> d) {
        StringBuilder sb = new StringBuilder();
        sb.append("n=").append(d.size());
        for (NavProto.Destination x : d) {
            sb.append(" [").append(x.index).append(':');
            if (x.hasStation) {
                sb.append(" station kw=").append(x.maxPowerKw)
                        .append(" dep=").append(x.departureWh)
                        .append("Wh chg=").append(x.chargeSeconds).append('s');
            } else {
                sb.append(" -");
            }
            sb.append(']');
        }
        return sb.toString();
    }

    private void publish() {
        int s;
        if (cancelling) {
            s = ST_CANCELLING;
        } else if (owned) {
            s = activeSeen ? ST_ACTIVE : ST_REQUESTED;
        } else if (!startsOn()) {
            s = ST_OFF;
        } else if (journalBroken) {
            s = ST_ERROR;
        } else if (!navActive || target == null) {
            s = ST_IDLE;
        } else if (latched && latchedId == targetId) {
            s = ST_DONE;
        } else if (waitReason.startsWith("hands off")) {
            s = ST_HANDS_OFF;
        } else if (waitReason.startsWith("vehicle interface")) {
            s = ST_ERROR;
        } else {
            s = ST_WAITING;
        }
        if (s != pubState) {
            logger.log("state " + stateName(pubState) + " -> " + stateName(s));
        }
        pubState = s;
        pubNavActive = navActive;
        NavProto.Destination focus = target != null ? target
                : (dests.isEmpty() ? null : dests.get(0));
        NavProto.Remaining r = remainingFor(focus);
        pubMeters = r == null ? -1 : r.meters;
        pubSeconds = r == null ? -1 : r.seconds;
        if (focus == target && target != null) {
            pubIsCharger = true;
            pubKw = targetKw;
        } else {
            pubIsCharger = focus != null && focus.hasStation;
            pubKw = focus != null && focus.hasStation ? focus.maxPowerKw : -1;
        }
        boolean station = focus != null && focus.hasStation;
        pubDepWh = station ? focus.departureWh : -1;
        pubChgS = station ? focus.chargeSeconds : -1;
        pubWait = s == ST_WAITING || s == ST_HANDS_OFF || s == ST_ERROR ? waitCode : "";
    }
}
