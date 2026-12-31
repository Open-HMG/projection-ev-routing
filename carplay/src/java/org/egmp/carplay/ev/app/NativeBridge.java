package org.egmp.carplay.ev.app;
/** SPDX-License-Identifier: GPL-3.0-or-later
 * Only loaded in Iap2ServerApp, after exact library-hash verification.
 * Byte arrays carry standard UTF-8, avoiding JNI modified-UTF-8 strings.
 */
public final class NativeBridge {
    private NativeBridge() {}
    public static void load(String path){System.load(path);}
    public static native int open();
    public static native void reset();
    public static native void shutdown();
    public static native int send(long clientHandle, int[] sample, byte[] charging, byte[] consumption);
    public static native int stop(long clientHandle);
    /**
     * Reads the next stop of Apple Maps' route from the iAP2 library (rg_tap.c): NextStop. All
     * three with the native lock held.
     * mode: 0 puts the library back as it was, 2 reads the updates and asks the iPhone for the
     * charging facts too. Below 0: refused, and nothing is changed (NextStop.refusal).
     */
    public static native int nextStopArm(int mode);
    /** The phone is gone: what it said about its route is dropped. */
    public static native void nextStopForget();
    /**
     * 32, or 0 when not armed. -1 in a field: not known (for this stop).
     *   0 mode  1 updates read  2 malformed  3 ids seen in a form not expected (bits)
     *   4 route starts asking for the charging facts  5 stock ones  6 starts since an update
     *   7 stop number: another one, another next stop  8 ids known (bits)  9 stop type is this stop's
     *   10 route guidance state  11 stop type  12 metres  13 seconds  14 stations  15 DC watts, 0 none
     *   16 17 18 battery on arrival, on departure, at the end, Wh  19 routes ended
     *   20..31 the first four stations: connector type, volts, watts
     */
    public static native int nextStopRead(int[] out);
}
