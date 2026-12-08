package com.google.android.projection.protocol;

import java.util.Collections;

/**
 * PrecondCore's input from a route source that only knows the next stop: whether it is
 * a DC charger, its power, and the distance and time to it. Google Maps' route data
 * (NavProto, via Precond) gives PrecondCore every stop; Apple's route guidance (iAP2
 * RouteGuidanceUpdate, as Phone Turn-by-Turn reads it in the CarPlay display app) gives
 * the distance and time remaining and the destination's name, but nothing found so far
 * says a stop is a charger or gives its power (#42, section 4). This is the interface
 * such a source feeds once it has a charger signal; nothing calls it yet.
 *
 * Each call maps onto what PrecondCore already decides on, so the same rules hold
 * (thresholds, start limit, arrival, cancel on a lost route or a changed target):
 *   guiding(true|false)                  onNavStatus(1 ACTIVE | 0)
 *   next(stop, kw, meters, seconds)      onDestinations([stop 0: a charger of kw, or not])
 *                                        and onRemaining([meters, seconds])
 * kw <= 0: the next stop isn't a charger (or isn't known to be one): no target, and a
 * request held for an earlier target is cancelled. stop: anything that names the stop
 * (its name or address), so a new stop is a new target; null if there is none.
 *
 * Same thread rules as PrecondCore: call from its thread, then tick() as usual.
 */
public final class ChargerAhead {
    private final PrecondCore core;

    public ChargerAhead(PrecondCore core) {
        this.core = core;
    }

    public void guiding(boolean on, long now) {
        core.onNavStatus(on ? 1 : 0, now);
    }

    public void next(String stop, int chargerKw, int meters, int seconds, long now) {
        int key = stop == null || stop.isEmpty() ? 0 : stop.hashCode();
        boolean charger = chargerKw > 0;
        core.onDestinations(Collections.singletonList(
                new NavProto.Destination(0, charger, -1, -1, charger ? chargerKw : -1, key)), now);
        core.onRemaining(Collections.singletonList(new NavProto.Remaining(meters, seconds)), now);
    }
}
