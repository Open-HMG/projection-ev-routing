package android.app;

/** Host test shim: the app EvCar.appContext() finds (none, unless a test sets one). */
public final class ActivityThread {
    public static android.content.Context app;

    private ActivityThread() {}

    public static android.content.Context currentApplication() {
        return app;
    }
}
