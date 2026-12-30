// Host-test shim: the android.jar stub throws "Stub!".
package android.os;
public final class SystemClock {
    /** a test's own clock, ms; -1: the real one */
    public static volatile long testMs = -1;
    /** what the unit slept, ms: elapsedRealtime counts it, uptimeMillis doesn't */
    public static volatile long sleptMs;
    public static long uptimeMillis() { return testMs >= 0 ? testMs : System.nanoTime() / 1000000L; }
    public static long elapsedRealtime() { return uptimeMillis() + sleptMs; }
    public static long elapsedRealtimeNanos() { return testMs >= 0 ? elapsedRealtime() * 1000000L : System.nanoTime() + sleptMs * 1000000L; }
    public static void sleep(long ms) {
        if (testMs >= 0) { testMs += ms; return; }
        try { Thread.sleep(ms); } catch (InterruptedException e) { }
    }
}
