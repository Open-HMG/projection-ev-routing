package android.os;

/** Host test shim: there's one thread, the caller's. */
public final class Looper {
    static final Looper ONE = new Looper();

    private Looper() {}

    public static Looper getMainLooper() {
        return ONE;
    }

    public Thread getThread() {
        return Thread.currentThread();
    }
}
