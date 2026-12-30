package android.os;

import java.util.ArrayList;
import java.util.List;

/** Host test shim: post() runs at once on the caller's thread; postDelayed() waits for runDelayed(). */
public class Handler {
    private static final List<Runnable> delayed = new ArrayList<Runnable>();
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
        delayed.add(r);
        return true;
    }

    public final void removeCallbacks(Runnable r) {
        while (delayed.remove(r)) {
            // each time it was posted
        }
    }

    /** what was waiting, as if its time had come; not what that posts in turn */
    public static void runDelayed() {
        List<Runnable> due = new ArrayList<Runnable>(delayed);
        delayed.clear();
        for (Runnable r : due) {
            r.run();
        }
    }
}
