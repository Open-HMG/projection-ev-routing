package com.google.android.projection.protocol;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PrecondCore's car, in the relay service: HMG-API's readings and its reviewed
 * "conditioning" command. The core's command profile maps onto it as:
 *   Start    (65 km, 66 min, 62 = 2,3) -> conditioning auto-start &lt;km&gt; &lt;min&gt;, if it's nobody else's
 *   Maintain (65 km, 66 min every 5 s) -> conditioning route &lt;km&gt; &lt;min&gt;
 *   Cancel   (65 2047, 66 1023, 62 = 0,0) -> conditioning stop, only if it's ours
 *
 * HMG-API keeps the guards: one conditioning state for the unit, a stop by hand wins over
 * automatic starts, the car's own checks before a start (READY, the Battery Conditioning
 * setting, a warm pack), and an end to it when the car's indicator doesn't come on in time.
 * Never "warm" and never a manual "start" from here, which would go past them.
 *
 * Any mod may stop the conditioning, so a stop is sent only while HMG-API names this mod as
 * its holder. The status and the stop are two calls: that narrows the window in which
 * somebody else takes over, it doesn't close it.
 * Without the owner's permission HMG-API doesn't name the holder; the stop then goes by
 * conditioning.owned alone.
 */
final class RelayVehicle implements PrecondCore.Vehicle {
    static final String READY = "hv.ready", SETTING = "hv.conditioning", INDICATOR = "hv.conditioning_active";
    /** a refused start is tried again after this: the pack may have cooled, the owner allowed it */
    static final long REFUSED_RETRY_MS = 5 * 60 * 1000L;
    /** ... and one while somebody else's request waits for the car */
    static final long HANDS_OFF_RETRY_MS = 60 * 1000L;
    private static final Pattern STATUS = Pattern.compile("ok [a-z_]+(?: \\(([^()]+)\\))?");

    /** the policy's answer for the route the core follows, asked again before a start is sent */
    interface Permission {
        boolean mayStart();
    }

    /** "a request may be ours", kept in a file across restarts (null: in memory, the host test) */
    static final class Owned {
        private final File file;
        private final PrecondCore.Logger log;
        boolean owned;

        Owned(File file, PrecondCore.Logger log) {
            this.file = file;
            this.log = log;
            owned = file != null && file.isFile();
        }

        void set(boolean o) {
            owned = o;
            if (file == null) {
                return;
            }
            try {
                if (o) {
                    new FileOutputStream(file).close();
                } else if (file.isFile() && !file.delete()) {
                    log.log("can't clear " + file);
                }
            } catch (Exception e) {
                log.log("can't record ownership: " + e);   // the journal has it too
            }
        }
    }

    private final PrecondLoop.Api api;
    private final String mod;
    private final Permission permission;
    final Owned owned;
    /** the three readings, from one call for the three questions the core asks at once; null: none left */
    private Map<String, String> read;
    private int km = -1, min = -1;
    private boolean started;

    /** mod: this mod's id, as HMG-API names a holder */
    RelayVehicle(PrecondLoop.Api api, String mod, Owned owned, Permission permission) {
        this.api = api;
        this.mod = mod;
        this.owned = owned;
        this.permission = permission;
    }

    /** HMG-API answers readings and commands only on a car it has a map for; reads that fail say so. */
    @Override
    public boolean compatible() {
        return true;
    }

    @Override
    public int readEnabled() throws Exception {
        read = null;   // the first of the core's three questions: a new round
        return reading(SETTING);
    }

    @Override
    public int readReady() throws Exception {
        return reading(READY);
    }

    @Override
    public int readIndicator() throws Exception {
        int v = reading(INDICATOR);
        read = null;   // the last of them
        return v;
    }

    /** Throws for "-" (the car doesn't answer): no start, and a held request ends in 5 min. */
    private int reading(String name) throws Exception {
        if (read == null) {
            read = api.vehicle(SETTING, READY, INDICATOR);
        }
        String v = read.get(name);
        if (v == null || "-".equals(v)) {
            read = null;
            throw new IllegalStateException(name + " not readable");
        }
        return (int) Double.parseDouble(v);
    }

    @Override
    public void write(int transaction, int[] values) throws Exception {
        if (transaction == PrecondCore.TX_ROUTE_KM && values.length == 1) {
            km = values[0];
            return;
        }
        if (transaction == PrecondCore.TX_REMAIN_MIN && values.length == 1) {
            min = values[0];
            if (started && routeKnown()) {
                route();   // Maintain: the pair is complete once the minutes come
            }
            return;
        }
        if (transaction == PrecondCore.TX_STATION && values.length == 2) {
            if (values[0] == 2 && values[1] == 3) {
                start();
                return;
            }
            if (values[0] == 0 && values[1] == 0) {
                stop();
                return;
            }
        }
        throw new IllegalArgumentException("command outside the preconditioning profile");
    }

    /** HMG-API spaces its own writes to the car. */
    @Override
    public void pause(long ms) {
    }

    private boolean routeKnown() {
        return km >= 0 && km <= PrecondCore.KM_MAX && min >= 0 && min <= PrecondCore.MIN_MAX;
    }

    private void start() throws Exception {
        if (!routeKnown()) {
            throw new PrecondCore.Refused("refused", "start without route values", REFUSED_RETRY_MS);
        }
        if (!permission.mayStart()) {
            throw new PrecondCore.Refused("refused", "automatic preconditioning is off, or not for this car", HANDS_OFF_RETRY_MS);
        }
        askFirst();
        owned.set(true);   // before the start: a crash from here on must find it
        String answer;
        try {
            answer = api.command("conditioning", "auto-start", String.valueOf(km), String.valueOf(min));
        } catch (Exception e) {
            String code = refusal(e.getMessage());
            if (code == null) {
                throw e;   // it may have been sent: the core cancels
            }
            owned.set(false);
            throw new PrecondCore.Refused(code, e.getMessage(), REFUSED_RETRY_MS);
        }
        if (answer.startsWith("ok already conditioning") && !answer.contains("(" + mod + ")")) {
            owned.set(false);
            throw new PrecondCore.Refused("hands_off", "hands off: " + answer.substring(3), HANDS_OFF_RETRY_MS);
        }
        started = true;
    }

    /**
     * Whose the request is, before "ours" is recorded: after a crash that record alone lets a
     * stop go out where HMG-API doesn't say who the holder is (no permission), and it would be
     * another mod's. Nothing has been sent yet, so no failure here needs a cancel.
     */
    private void askFirst() throws PrecondCore.Refused {
        String holder;
        try {
            holder = holder(api.command("conditioning", "status"));
        } catch (Exception e) {
            String code = refusal(e.getMessage());
            if (code == null) {
                throw new PrecondCore.Refused("status_unreadable", "HMG-API doesn't say who has the conditioning: " + e.getMessage(), HANDS_OFF_RETRY_MS);
            }
            throw new PrecondCore.Refused(code, e.getMessage(), REFUSED_RETRY_MS);
        }
        if (holder != null && holder.length() > 0 && !holder.equals(mod)) {
            throw new PrecondCore.Refused("hands_off", "hands off: already conditioning (" + holder + ")", HANDS_OFF_RETRY_MS);
        }
    }

    private void route() throws Exception {
        try {
            api.command("conditioning", "route", String.valueOf(km), String.valueOf(min));
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).startsWith("refused: only the mod conditioning")) {
                started = false;
                owned.set(false);
                throw new PrecondCore.Lost(e.getMessage());
            }
            if ("refused_permission".equals(refusal(e.getMessage()))) {
                try {
                    stop();   // the owner took the permission back: HMG-API leaves the request running
                } catch (Exception failed) {
                    started = true;   // it still runs: the core's next values come here again
                    throw failed;
                }
                throw new PrecondCore.Lost(e.getMessage());
            }
            throw e;
        }
    }

    private void stop() throws Exception {
        started = false;
        String holder;
        try {
            holder = holder(api.command("conditioning", "status"));
        } catch (Exception e) {
            if (!String.valueOf(e.getMessage()).startsWith("refused: ")) {
                throw e;   // HMG-API isn't there: the core tries again
            }
            holder = null;   // no permission any more, which a stop doesn't need
        }
        if (holder == null ? !owned.owned : !holder.equals(mod)) {
            owned.set(false);
            return;
        }
        api.command("conditioning", "stop");
        owned.set(false);
    }

    /**
     * A refused start's wait code, by HMG-API's text; null when the start may have gone out.
     * Every refusal comes before HMG-API writes to the car but one: "the car's service
     * failed", which it also answers when the car broke off in the middle of the start.
     */
    static String refusal(String text) {
        if (text == null || !text.startsWith("refused: ") || text.contains("the car's service failed")) {
            return null;
        }
        if (text.contains("the pack is warm")) {
            return "refused_warm";
        }
        if (text.contains("stopped by hand")) {
            return "refused_hand";
        }
        if (text.contains("didn't start conditioning last time")) {
            return "refused_timeout";
        }
        if (text.contains("the owner") && text.contains("allow")) {
            return "refused_permission";
        }
        return "refused";
    }

    /**
     * Who holds the request, by HMG-API's status ("ok active (egmp-aa-ev)"): a mod's id, ""
     * when nobody does, null for an answer we don't know. The name counts and not the state:
     * after a start the car broke off it is "ok off (egmp-aa-ev)", and the request is there.
     */
    static String holder(String status) {
        Matcher m = STATUS.matcher(status == null ? "" : status.trim());
        if (!m.matches()) {
            return null;
        }
        return m.group(1) == null ? "" : m.group(1);
    }
}
