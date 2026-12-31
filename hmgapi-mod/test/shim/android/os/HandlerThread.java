package android.os;

/** Host test shim: nothing runs on it, Handler's shim runs the work at once. */
public class HandlerThread extends Thread {
    public HandlerThread(String name) {
        super(name);
    }

    public Looper getLooper() {
        return Looper.ONE;
    }
}
