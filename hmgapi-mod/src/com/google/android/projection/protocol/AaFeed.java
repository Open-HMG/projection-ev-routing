package com.google.android.projection.protocol;

import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Google Maps' route in one Android Auto session, as the facts lines the relay service
 * takes (PrecondFacts): the guidance state, the stops ("S" messages) and the distances to
 * them ("P"), each kept until the next one. Pure Java, one thread (Precond's).
 */
final class AaFeed {
    /** unsigned decimal; tells this session from the last one, and says nothing else */
    final String sid;
    private final int salt;
    private long seq;
    private int rt;
    private int guide = PrecondFacts.ENDED;
    private long at;
    private List<NavProto.Destination> stops = Collections.<NavProto.Destination>emptyList();
    private List<NavProto.Remaining> rems = Collections.<NavProto.Remaining>emptyList();

    AaFeed(Random random) {
        sid = String.valueOf(random.nextLong() >>> 1);
        salt = random.nextInt();
    }

    /** the relay has heard of this session */
    boolean used() {
        return seq > 0;
    }

    boolean guiding() {
        return guide != PrecondFacts.ENDED;
    }

    /** AA NavigationState: 1 ACTIVE, 3 REROUTING; anything else isn't guiding. True for a change. */
    boolean onNavStatus(int status, long now) {
        int g = status == 1 ? PrecondFacts.ACTIVE : status == 3 ? PrecondFacts.REROUTING : PrecondFacts.ENDED;
        at = now;
        if (g == guide) {
            return false;
        }
        if (guide == PrecondFacts.ENDED) {
            rt++;
        } else if (g == PrecondFacts.ENDED) {
            stops = Collections.<NavProto.Destination>emptyList();
            rems = Collections.<NavProto.Remaining>emptyList();
        }
        guide = g;
        return true;
    }

    /** An empty list is no news: Maps sends some updates without. True for a change. */
    boolean onDestinations(List<NavProto.Destination> d, long now) {
        if (d.isEmpty()) {
            return false;
        }
        at = now;
        boolean changed = !PrecondFacts.stops(d).equals(PrecondFacts.stops(stops));
        stops = d;
        return changed;
    }

    /** True for the first distances to these stops; the next ones can wait for their turn. */
    boolean onRemaining(List<NavProto.Remaining> r, long now) {
        if (r.isEmpty()) {
            return false;
        }
        at = now;
        boolean first = r.size() != rems.size();
        rems = r;
        return first;
    }

    /** The next line. */
    String line() {
        PrecondFacts f = new PrecondFacts();
        f.src = PrecondHub.AA;
        f.sid = sid;
        f.seq = ++seq;
        f.rt = rt;
        f.guide = guide;
        f.t = at;
        for (NavProto.Destination d : stops) {
            f.stops.add(new NavProto.Destination(d.index, d.hasStation, d.departureWh, d.chargeSeconds,
                    d.maxPowerKw, key(d.key)));
        }
        f.rems.addAll(rems);
        return f.line();
    }

    String bye() {
        return "bye " + PrecondHub.AA + ' ' + sid;
    }

    /** NavProto's hash of the address, salted: only this session's lines can be told apart by it */
    private int key(int k) {
        return k == 0 ? 0 : k == salt ? k : k ^ salt;
    }
}
