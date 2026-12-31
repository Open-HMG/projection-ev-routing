package android.os;

import java.util.ArrayList;
import java.util.List;

/** Host test shim: post() runs at once on the caller's thread; postDelayed() waits for runDue(), by SystemClock's shim. */
public class Handler {
    private static final class Delayed {
        final Runnable what;
        final long at;

        Delayed(Runnable what, long at) {
            this.what = what;
            this.at = at;
        }
    }

    private static final List<Delayed> delayed = new ArrayList<Delayed>();
    private final Looper looper;

    public Handler(Looper looper) {
        this.looper = looper;
    }

    public final Looper getLooper() {
        return looper;
    }

    public final boolean post(Runnable r) {
        r.run();
        return true;
    }

    public final boolean postDelayed(Runnable r, long ms) {
        delayed.add(new Delayed(r, SystemClock.uptimeMillis() + ms));
        return true;
    }

    public final void removeCallbacks(Runnable r) {
        for (Delayed d : new ArrayList<Delayed>(delayed)) {
            if (d.what == r) {
                delayed.remove(d);
            }
        }
    }

    /** what was waiting and has its time come */
    public static void runDue() {
        for (Delayed d : new ArrayList<Delayed>(delayed)) {
            if (d.at <= SystemClock.uptimeMillis() && delayed.remove(d)) {
                d.what.run();
            }
        }
    }
}
