package com.google.android.projection.protocol;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Google's app's half of the automatic battery preconditioning (docs/PRECONDITIONING.md):
 * hands the relay service the route Google Maps guides on, and keeps its last answer for
 * the EV log and the learners. What is started and stopped is decided there, for both
 * phones (PrecondLoop, PrecondCore); nothing here talks to the car.
 *
 * Entry points (called from HmgApiEntry's hooks, each wrapped in a catch-all there too;
 * none of them ever throws):
 *   watch()                  GPM's process started and the route is read: the thread, so
 *                            that a CarPlay route reaches the log and the learners too
 *   onSessionStart(Context)  gpm.sensor_source.init (an AA connection): a new session
 *   onNavDump(String)        gpm.navigation_status.next_turn event 33: the
 *                            "S ..." / "P ..." route payloads, which the
 *                            Wireless CarPlay + Android Auto mod's library
 *                            patch hands over (without it there are none)
 *   onNavStatus(int)         gpm.navigation_status.status: AA NavigationState
 *   check()                  a setting changed (Google's app only: HmgApiEntry.sInGpm)
 *   stop()                   gpm.receiver.destroy and
 *                            gpm.receiver_service.disconnected (AA session end)
 *
 * With the mod's "preconditioning" setting off and "Learn this car" on, the route is still
 * read (HmgApiEntry.routeDataOn), for the charger's power: the relay then starts nothing.
 *
 * What is sent, and when: a changed state or stop at once, distances every 2 s at most, and
 * everything again every 5 s while guiding, so that the relay knows this side is alive. With
 * no Android Auto route it asks for the status every 30 s, or every 5 s during a CarPlay one.
 * An answer is the status from before the line, so after a change it asks again in 1 s.
 *
 * Everything runs on one HandlerThread.
 */
public final class Precond {
    static final String TAG = "EvPrecond";
    /** the ownership journal up to 0.9.0-beta.2; the relay service keeps it now */
    private static final String OLD_JOURNAL = "evprecond.owned";
    static final long REMAINING_MS = 2000, SOON_MS = 1000, HEARTBEAT_MS = 5000, IDLE_MS = 30 * 1000L;
    /** an answer older than this says nothing any more: during a route, and asking every IDLE_MS */
    static final long STATUS_MS = 30 * 1000L, STATUS_IDLE_MS = 75 * 1000L;
    static final String RELAY_DOWN = "relay_down";

    private static final Object LOCK = new Object();
    private static Handler sHandler;
    private static boolean sLoggedParseError;
    /** the last answer, or what stands in for it; replaced whole, read from any thread */
    static volatile Status sStatus = Status.none(PrecondCore.ST_OFF, 0, false);
    private static volatile long sGoodForMs = STATUS_IDLE_MS;

    // the handler thread's
    private static AaFeed sFeed = new AaFeed(new SecureRandom());
    private static Context sContext;
    private static long sSentAt;
    private static boolean sRelayDown;

    private Precond() {}

    /** One answer of the relay (RelayService has the fields). Immutable. */
    static final class Status {
        /** uptimeMillis, which stops while the unit sleeps, as the Handler's delay to the next question does */
        final long at;
        /** false: nobody asks at the moment, so it doesn't get old */
        final boolean asking;
        final String source, wait;
        final int state, meters, seconds, kw, departureWh, chargeSeconds;
        final boolean guiding, station, notice;

        private Status(long at, boolean asking, String source, int state, String wait, boolean guiding, int meters,
                int seconds, boolean station, int kw, int departureWh, int chargeSeconds, boolean notice) {
            this.at = at;
            this.asking = asking;
            this.source = source;
            this.state = state;
            this.wait = wait;
            this.guiding = guiding;
            this.meters = meters;
            this.seconds = seconds;
            this.station = station;
            this.kw = kw;
            this.departureWh = departureWh;
            this.chargeSeconds = chargeSeconds;
            this.notice = notice;
        }

        /** no route */
        static Status none(int state, long at, boolean asking) {
            return new Status(at, asking, "", state, state == PrecondCore.ST_ERROR ? RELAY_DOWN : "", false,
                    -1, -1, false, -1, -1, -1, false);
        }

        /** null for anything but a status line of this version */
        static Status parse(String line, long now) {
            String[] w = line == null ? new String[0] : line.split(" ");
            if (w.length < 13 || !"ok".equals(w[0]) || !"1".equals(w[1])) {
                return null;
            }
            try {
                return new Status(now, true, "-".equals(w[2]) ? "" : w[2], Integer.parseInt(w[3]),
                        "-".equals(w[4]) ? "" : w[4], "1".equals(w[5]), number(w[6]), number(w[7]), "1".equals(w[8]),
                        number(w[9]), number(w[10]), number(w[11]), "1".equals(w[12]));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static int number(String s) {
            return "-".equals(s) ? -1 : Integer.parseInt(s);
        }
    }

    // ---- read-only getters for other components (the EV log, the learners) ---------

    /** The last answer; once it is too old (STATUS_MS): ST_ERROR, "relay_down", no route. */
    private static Status status() {
        Status s = sStatus;
        return s.asking && SystemClock.uptimeMillis() - s.at > sGoodForMs ? Status.none(PrecondCore.ST_ERROR, s.at, true) : s;
    }

    /** PrecondCore.ST_* (ST_OFF before anything was asked). */
    public static int state() {
        return status().state;
    }

    public static String stateName() {
        return PrecondCore.stateName(state());
    }

    public static boolean navActive() {
        return status().guiding;
    }

    /** Metres to the selected charger, else to the next stop; -1 unknown. */
    public static int remainingMeters() {
        return status().meters;
    }

    /** Seconds to the selected charger, else to the next stop; -1 unknown. */
    public static int remainingSeconds() {
        return status().seconds;
    }

    public static boolean isCharger() {
        return status().station;
    }

    /** Charger power of that stop in kW; -1 unknown. */
    public static int chargerKw() {
        return status().kw;
    }

    /** The phone's planned departure energy at that charging stop, Wh; -1 unknown. */
    public static int chargerDepartureWh() {
        return status().departureWh;
    }

    /** The phone's planned charging time at that charging stop, s; -1 unknown. */
    public static int chargerChargeSeconds() {
        return status().chargeSeconds;
    }

    /** Why preconditioning is waiting (PrecondCore.waitCode, or "relay_down"); "" none. */
    public static String waitCode() {
        return status().wait;
    }

    /** Whose route the getters above are about: "aa" (Google Maps), "cp" (Apple Maps), "" no route. */
    public static String source() {
        Status s = status();
        return s.guiding ? s.source : "";
    }

    // ---- entry points ----------------------------------------------------------

    /** What an entry point does on the handler thread. */
    private interface Step {
        void run(long now) throws Exception;
    }

    private static void post(Handler h, final String what, final Step step) {
        h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    step.run(now());
                } catch (Throwable t) {
                    Log.w(TAG, what + " failed: " + t);
                }
            }
        });
    }

    /** GPM's process started, and the route is read (HmgApiEntry.appLoaded). */
    public static void watch() {
        try {
            post(ensure(), "watch", new Step() {
                @Override
                public void run(long now) {
                    ask(now);
                }
            });
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    public static void onSessionStart(final Context ctx) {
        try {
            post(ensure(), "session start", new Step() {
                @Override
                public void run(long now) {
                    use(ctx);
                    newSession();   // one whose end wasn't seen
                    ask(now);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "init failed: " + t);
        }
    }

    public static void onNavDump(final String line) {
        try {
            if (line == null || line.length() < 2
                    || (line.charAt(0) != 'S' && line.charAt(0) != 'P')) {
                return;
            }
            post(ensure(), "dump", new Step() {
                @Override
                public void run(long now) {
                    handleDump(line, now);
                }
            });
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    public static void onNavStatus(final int status) {
        try {
            post(ensure(), "status", new Step() {
                @Override
                public void run(long now) {
                    if (sFeed.onNavStatus(status, now)) {
                        sendFacts(now);
                        next(SOON_MS);
                    }
                }
            });
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    /**
     * A setting changed while the route is read. The relay reads the settings itself (every
     * 10 s during a route); this only keeps the status here going, or starts it.
     */
    public static void check() {
        try {
            post(ensure(), "check", new Step() {
                @Override
                public void run(long now) {
                    ask(now);
                }
            });
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    /** AA session end: the relay ends what it asked for on this route. Waits up to 1.5 s. */
    public static void stop() {
        try {
            Handler h;
            synchronized (LOCK) {
                h = sHandler;
            }
            if (h == null) {
                return;
            }
            final CountDownLatch done = new CountDownLatch(1);
            post(h, "stop", new Step() {
                @Override
                public void run(long now) {
                    try {
                        newSession();
                        boolean on = HmgApiEntry.routeDataOn();
                        if (!on || !PrecondHub.CP.equals(sStatus.source)) {
                            noRoute(on);
                        }
                        next(SOON_MS);   // what the relay made of it
                    } finally {
                        done.countDown();
                    }
                }
            });
            if (Thread.currentThread() != h.getLooper().getThread()) {
                done.await(1500, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    // ---- internals (handler thread unless noted) -------------------------------

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    /** Any thread. Creates the thread once; returns the handler. */
    private static Handler ensure() {
        synchronized (LOCK) {
            if (sHandler != null) {
                return sHandler;
            }
            HandlerThread t = new HandlerThread(TAG);
            t.start();
            sHandler = new Handler(t.getLooper());
            sStatus = Status.none(PrecondCore.ST_OFF, SystemClock.uptimeMillis(), true);
            Log.i(TAG, "started");
            return sHandler;
        }
    }

    /** The app's context, once there is one (watch() comes before it): for the notice, and beta 2's journal goes. */
    private static void use(Context ctx) {
        if (ctx == null || sContext != null) {
            return;
        }
        sContext = ctx;
        File dir = ctx.getFilesDir();
        if (dir != null) {
            new File(dir, OLD_JOURNAL).delete();
        }
    }

    /**
     * The head unit's own toast, shown over any app (Android Auto included): the
     * broadcast the stock apps send, the same as HMG-API's hmgapi.hook.Notices.toast.
     */
    static void toast(Context ctx, String text) {
        if (ctx == null) {
            Log.w(TAG, "no context for the notice: " + text);
            return;
        }
        ctx.sendBroadcast(new android.content.Intent("com.hkmc.intent.action.TOAST")
                .putExtra("com.hkmc.intent.extra.TOAST_MESSAGE", text)
                .putExtra("com.hkmc.intent.extra.TOAST_POPUPSHOWING", true));
    }

    private static Context appContext() {
        try {
            return (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void handleDump(String line, long now) {
        NavProto.Dump d;
        try {
            d = NavProto.parse(line);
        } catch (NavProto.ParseException e) {
            if (!sLoggedParseError) {
                sLoggedParseError = true;
                Log.w(TAG, "NAVDUMP " + line.charAt(0) + " not parsed: "
                        + e.getMessage() + " (logged once)");
            }
            return;
        }
        if (d == null) {
            return;
        }
        // a repeated stop list, and distances out of their turn, go with the next line or the heartbeat
        boolean change = d.kind == 'S' ? sFeed.onDestinations(d.destinations, now) : sFeed.onRemaining(d.remaining, now);
        if (sFeed.guiding() && (change || d.kind == 'P' && now - sSentAt >= REMAINING_MS)) {
            sendFacts(now);
            if (change) {
                next(SOON_MS);
            }
        }
    }

    /** Tells the relay the session is over, and starts the next one's feed. */
    private static void newSession() {
        AaFeed old = sFeed;
        sFeed = new AaFeed(new SecureRandom());
        if (old.used()) {
            exchange(old.bye());
        }
    }

    private static void sendFacts(long now) {
        sSentAt = now;
        take(exchange(sFeed.line()));
    }

    /** The route as it is, or without one just the status. */
    private static void ask(long now) {
        use(appContext());
        if (sFeed.guiding()) {
            sendFacts(now);
        } else {
            take(exchange("precond"));
        }
    }

    /** For the getters, ahead of the relay's own word: no route. on: somebody still asks. */
    private static void noRoute(boolean on) {
        sStatus = Status.none(!on || sStatus.state == PrecondCore.ST_OFF ? PrecondCore.ST_OFF : PrecondCore.ST_IDLE,
                SystemClock.uptimeMillis(), on);
    }

    /** The relay's answer: kept for the getters, its notice shown; and when to ask next. */
    private static void take(String answer) {
        Status s = Status.parse(answer, SystemClock.uptimeMillis());
        if ((s == null) != sRelayDown) {
            sRelayDown = s == null;
            Log.i(TAG, sRelayDown ? "the relay service doesn't answer" : "the relay service answers");
        }
        if (s != null) {
            sStatus = s;
        }
        if (!sFeed.guiding() && sStatus.guiding && PrecondHub.AA.equals(sStatus.source)) {
            noRoute(true);   // the relay hasn't got to the route's end yet, and we know better
            next(SOON_MS);
        } else {
            next(sFeed.guiding() || PrecondHub.CP.equals(sStatus.source) ? HEARTBEAT_MS : IDLE_MS);
        }
        if (s != null && s.notice) {
            toast(sContext, PrecondCore.SETTING_OFF_NOTICE);
        }
    }

    /** null when the relay doesn't answer. Never logged: a line names its session and stops. */
    private static String exchange(String line) {
        try {
            return Relay.sTransport.exchange(line);
        } catch (Exception e) {
            return null;
        }
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            try {
                if (sFeed.guiding() || HmgApiEntry.routeDataOn()) {
                    ask(now());
                }
            } catch (Throwable t) {
                Log.w(TAG, "tick failed: " + t);
            }
        }
    };

    /** The next heartbeat or question, in place of the one that was due. */
    private static void next(long ms) {
        sGoodForMs = ms == IDLE_MS ? STATUS_IDLE_MS : STATUS_MS;
        sHandler.removeCallbacks(TICK);
        sHandler.postDelayed(TICK, ms);
    }
}
