package com.google.android.projection.protocol;

import java.util.HashSet;
import java.util.Set;

/**
 * One PrecondCore for two phones: whose route it follows, and for how long a phone that
 * went quiet is believed. Pure Java, one thread (PrecondLoop's, in the relay service).
 *
 *   - The first phone that guides keeps the core until its route ends. If both guide and
 *     nobody has it, the one that began last does.
 *   - A phone that may not start anything (Policy: "watch only", or a blocked route) gives
 *     way to one that may.
 *   - A request is never handed over: the core stops it, and starts anew for the other one.
 *   - No line for LEASE_MS (the phone's app died, or its half of the mod did): the request
 *     is stopped. The same route coming back goes on with the starts it had left.
 *   - The iPhone sends only changes, so its data is also judged by its age, and nothing is
 *     started while it reroutes. Google Maps keeps its rules: it may start while rerouting.
 */
final class PrecondHub {
    static final String AA = "aa", CP = "cp";
    /** a phone's half of the mod sends at least every 5 s while guiding */
    static final long LEASE_MS = 30 * 1000L;
    /** iPhone only: no start on route data older than this ... */
    static final long CP_START_AGE_MS = 60 * 1000L;
    /** ... and no request held on data older than this */
    static final long CP_HOLD_AGE_MS = 10 * 60 * 1000L;

    /** May this phone's route start preconditioning? By the settings and the car. */
    interface Policy {
        boolean starts(String src);
    }

    private static final class Phone {
        final String src;
        PrecondFacts f;        // its last line; null before the first and after bye
        long heardAt;          // when that came
        long beganAt;          // when its guidance began
        boolean silent;        // LEASE_MS passed; the next line clears it
        boolean old;           // CP_HOLD_AGE_MS passed; only newer data clears it, not a repeat
        String watched = "";   // the charger last logged by watch()

        Phone(String src) {
            this.src = src;
        }

        boolean guiding() {
            return f != null && f.guide != PrecondFacts.ENDED && !silent && !old;
        }

        /** as the journal has it: "<1 aa|2 cp> <sid> <rt>" */
        String route() {
            return (AA.equals(src) ? "1 " : "2 ") + f.sid + " " + f.rt;
        }
    }

    private final PrecondCore core;
    private final Policy policy;
    private final PrecondCore.Logger log;
    private final Phone aa = new Phone(AA), cp = new Phone(CP);
    private Phone owner;
    private String tag = "";
    private String hold = "";
    private final Set<String> blocked = new HashSet<String>();
    /** the route PrecondCore's notice is for */
    private String noticeRoute = "";

    PrecondHub(PrecondCore c, Policy p, PrecondCore.Logger l) {
        core = c;
        policy = p;
        log = l;
        core.setSwitch(new PrecondCore.Switch() {
            @Override
            public boolean on() {
                return policy.starts(owner == null ? AA : owner.src);
            }
        });
        core.setNotice(new PrecondCore.Notice() {
            @Override
            public void show(String text) {
                noticeRoute = route();   // the phone's half shows it: status()
            }
        });
    }

    /** Whose route the core follows: "aa", "cp" or "". */
    String owner() {
        return owner == null ? "" : owner.src;
    }

    /** That route's name, "" for none. */
    String route() {
        return owner == null ? "" : owner.route();
    }

    /** The phone the core last worked for: what a core log line is about. */
    String tag() {
        return tag;
    }

    /** Has the driver something to be told on this route (the car's setting is off)? Once per route. */
    boolean notice() {
        return owner != null && noticeRoute.equals(route());
    }

    /** No start from either phone while code isn't "" (settings_unreadable). */
    void setHold(String code) {
        hold = code;
    }

    /**
     * No automatic start on this route: it had one before the relay service restarted, and
     * how many is no longer known.
     */
    void block(String route) {
        blocked.add(route);
    }

    boolean isBlocked(String route) {
        return blocked.contains(route);
    }

    /** One line. receivedAt: when it came in; now: when it's handled. */
    void onFacts(PrecondFacts f, long receivedAt, long now) {
        Phone p = phone(f.src);
        PrecondFacts last = p.f;
        boolean same = last != null && last.sid.equals(f.sid);
        if (same && f.seq <= last.seq) {
            return;   // late or repeated
        }
        boolean newRoute = !same || last.rt != f.rt;
        if (newRoute && p == owner) {
            release("route ended", now);
        }
        if (newRoute || last.guide == PrecondFacts.ENDED) {
            p.beganAt = now;
        }
        if (newRoute || f.t > last.t) {
            p.old = false;
        }
        p.silent = false;
        p.f = f;
        p.heardAt = receivedAt;
        if (!elect(now) && p == owner) {
            apply(now);
        }
        watch(p);
    }

    /** The phone's session ended. */
    void bye(String src, String sid, long now) {
        Phone p = phone(src);
        if (p.f == null || !p.f.sid.equals(sid)) {
            return;
        }
        if (p == owner) {
            release("session end", now);
        }
        p.f = null;
        elect(now);
    }

    /** Every PrecondCore.REFRESH_MS while busy(). */
    void tick(long now) {
        expire(aa, now);
        expire(cp, now);
        if (!elect(now) && owner != null) {
            core.setHold(holdFor(owner, now));   // the data ages without a line
        }
        core.tick(now);
    }

    boolean busy() {
        return core.busy() || aa.guiding() || cp.guiding();
    }

    /**
     * What the phones' halves are answered, but for the last field (notice 0|1, PrecondLoop):
     *   ok 1 &lt;aa|cp|-&gt; &lt;state&gt; &lt;wait|-&gt; &lt;guiding&gt; &lt;m&gt; &lt;s&gt; &lt;station&gt; &lt;kW&gt; &lt;departWh&gt; &lt;chargeS&gt;
     * "-" for a number that isn't known.
     */
    String status() {
        String wait = core.waitCode();
        return "ok 1 " + (owner == null ? "-" : owner.src) + ' ' + core.state() + ' '
                + (wait.length() == 0 ? "-" : wait) + ' ' + (core.navActive() ? 1 : 0) + ' '
                + number(core.remainingMeters()) + ' ' + number(core.remainingSeconds()) + ' '
                + (core.isCharger() ? 1 : 0) + ' ' + number(core.chargerKw()) + ' '
                + number(core.chargerDepartureWh()) + ' ' + number(core.chargerChargeSeconds());
    }

    private static String number(int v) {
        return v < 0 ? "-" : String.valueOf(v);
    }

    // ---- the rules ----------------------------------------------------------------

    private Phone phone(String src) {
        return AA.equals(src) ? aa : cp;
    }

    private boolean may(Phone p) {
        return policy.starts(p.src) && !blocked.contains(p.route());
    }

    /** Settles whose route it is; true when another phone got it (and its route is in the core). */
    private boolean elect(long now) {
        if (owner != null && !owner.guiding()) {
            release("route ended", now);
        }
        boolean a = aa.guiding(), c = cp.guiding();
        if (owner != null) {
            Phone other = owner == aa ? cp : aa;
            if (!other.guiding() || may(owner) || !may(other)) {
                return false;
            }
            release("the other phone may start it", now);
        }
        if (!a && !c) {
            return false;
        }
        Phone pick;
        if (a && c) {
            boolean ma = may(aa), mc = may(cp);
            pick = ma != mc ? (ma ? aa : cp) : (cp.beganAt > aa.beganAt ? cp : aa);
        } else {
            pick = a ? aa : cp;
        }
        owner = pick;
        tag = pick.src;
        log.log("[" + pick.src + "] has the route");
        apply(now);
        return true;
    }

    private void release(String why, long now) {
        core.pauseRoute(why, now);
        owner = null;
    }

    private void apply(long now) {
        PrecondFacts f = owner.f;
        core.onRoute(owner.route(), now);
        core.setHold(holdFor(owner, now));
        core.onNavStatus(f.guide == PrecondFacts.REROUTING ? 3 : 1, now);
        // the line is the whole picture: "-" is no stop and no distance, not "as before"
        if (f.rems.isEmpty()) {
            core.noDistances();   // before the stops: the old ones aren't theirs
        }
        if (f.stops.isEmpty()) {
            core.noStops(now);
        } else {
            core.onDestinations(f.stops, now);
        }
        core.onRemaining(f.rems, now);
    }

    private String holdFor(Phone p, long now) {
        if (hold.length() > 0) {
            return hold;
        }
        if (blocked.contains(p.route())) {
            return "restarted";
        }
        if (p == cp && p.f.guide == PrecondFacts.REROUTING) {
            return "rerouting";
        }
        if (p == cp && now - p.f.t > CP_START_AGE_MS) {
            return "old_data";
        }
        return "";
    }

    private void expire(Phone p, long now) {
        if (!p.guiding()) {
            return;
        }
        String why;
        if (now - p.heardAt > LEASE_MS) {
            p.silent = true;
            why = "no word from the phone's side for " + LEASE_MS / 1000 + " s";
        } else if (p == cp && now - p.f.t > CP_HOLD_AGE_MS) {
            p.old = true;
            why = "no route data for " + CP_HOLD_AGE_MS / 60000 + " min";
        } else {
            return;
        }
        if (p == owner) {
            release(why, now);
        }
    }

    /** "Watch only": which chargers the iPhone names, once each, and nothing asked of the car. */
    private void watch(Phone p) {
        if (p != cp || !p.guiding() || p.f.stops.isEmpty() || p.f.rems.isEmpty() || policy.starts(CP)) {
            return;
        }
        NavProto.Destination d = p.f.stops.get(0);
        NavProto.Remaining r = p.f.rems.get(0);
        if (!d.hasStation || d.maxPowerKw <= core.config().minDcKw || r.meters < 0 || r.seconds < 0) {
            return;
        }
        String charger = p.route() + " " + d.key;
        if (!charger.equals(p.watched)) {
            p.watched = charger;
            log.log("[cp] charger ahead: " + d.maxPowerKw + " kW, " + PrecondCore.km(r.meters) + " km, "
                    + PrecondCore.minutes(r.seconds) + " min (watch only)");
        }
    }
}
