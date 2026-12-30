package com.google.android.projection.protocol;

import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * PrecondCore's surface for PrecondTest and PrecondConfigTest, with the whole way the car
 * has in between: AaFeed, the facts line, PrecondFacts.parse, PrecondHub, the core. run.sh
 * compiles copies of the two tests against it (their "new PrecondCore(" replaced), so the
 * rules they hold the core to hold through the relay too. They leave out what Maps sends
 * after other stops when it's the same distance as before; AaFeed waits for that, so it is
 * sent again here.
 */
final class ReplayCore {
    private final PrecondCore core;
    private final PrecondHub hub;
    private AaFeed feed = new AaFeed(new Random(1));
    private int sessions = 1;
    private List<NavProto.Remaining> distance = Collections.<NavProto.Remaining>emptyList();
    private PrecondCore.Switch on;

    ReplayCore(PrecondCore.Vehicle v, PrecondCore.Journal j, PrecondCore.Logger l) {
        core = new PrecondCore(v, j, l);
        hub = new PrecondHub(core, new PrecondHub.Policy() {
            @Override
            public boolean starts(String src) {
                try {
                    return on == null || on.on();
                } catch (RuntimeException e) {
                    return false;
                }
            }
        }, l);
    }

    private void send(long t) {
        hub.onFacts(PrecondFacts.parse(feed.line()), t, t);
    }

    void onNavStatus(int status, long t) {
        feed.onNavStatus(status, t);
        send(t);
        if (!feed.guiding()) {
            distance = Collections.<NavProto.Remaining>emptyList();
        }
    }

    void onDestinations(List<NavProto.Destination> d, long t) {
        feed.onDestinations(d, t);
        send(t);
        onRemaining(distance, t);
    }

    void onRemaining(List<NavProto.Remaining> r, long t) {
        feed.onRemaining(r, t);
        send(t);
        distance = r.isEmpty() ? distance : r;
    }

    void stop(long t) {
        hub.bye("aa", feed.sid, t);
        distance = Collections.<NavProto.Remaining>emptyList();
        feed = new AaFeed(new Random(++sessions));
    }

    /** the phone's heartbeat, then the relay's own step */
    void tick(long t) {
        send(t);
        hub.tick(t);
    }

    void setSwitch(PrecondCore.Switch s) {
        on = s;
        core.setSwitch(s);
    }

    void setNotice(PrecondCore.Notice n) {
        core.setNotice(n);
    }

    void setConfig(PrecondCore.Config c, long t) {
        core.setConfig(c, t);
    }

    void recover(long t) {
        core.recover(t);
    }

    int state() {
        return core.state();
    }

    boolean navActive() {
        return core.navActive();
    }

    int remainingMeters() {
        return core.remainingMeters();
    }

    int remainingSeconds() {
        return core.remainingSeconds();
    }

    boolean isCharger() {
        return core.isCharger();
    }

    int chargerKw() {
        return core.chargerKw();
    }

    int chargerDepartureWh() {
        return core.chargerDepartureWh();
    }

    int chargerChargeSeconds() {
        return core.chargerChargeSeconds();
    }

    String waitCode() {
        return core.waitCode();
    }

    boolean busy() {
        return core.busy();
    }
}
