package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
/**
 * Reads what the Android Auto half has learned about the car from its relay service
 * (egmp-aa-ev's "relay": RelayService.State in hmgapi-mod/service), and tells it what the
 * iPhone got, for the EV log. This process (com.tcc.iap2server) can't write what is learned. Without the combined mod, or before the
 * Android Auto half has run, there is nothing to read and the CarPlay half keeps its
 * bundled profiles.
 *
 *   get capacity_wh   -> ok <Wh> <1|0>   (ok - : not learned yet)
 *   get dc_curve      -> ok <Wh>:<W> ...
 *   get consumption   -> ok 1 <level|-> <n> <coldAdd> <tempC|->   (ModelContracts.parseConsumption)
 *   tell carplay ...  -> ok   (statusLine)
 */
public final class RelayState {
    static final String SOCKET = "egmp-aa-ev.relay";
    static final int TIMEOUT_MS = 2000;

    /** one request line out, one answer line back */
    public interface Transport {
        String exchange(String request) throws Exception;
    }

    static final Transport LOCAL_SOCKET = new Transport() {
        public String exchange(String request) throws Exception {
            android.net.LocalSocket s = new android.net.LocalSocket();
            try {
                s.connect(new android.net.LocalSocketAddress(SOCKET, android.net.LocalSocketAddress.Namespace.ABSTRACT));
                s.setSoTimeout(TIMEOUT_MS);
                OutputStream out = s.getOutputStream();
                out.write((request + "\n").getBytes("UTF-8"));
                out.flush();
                return new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine();
            } finally {
                try {s.close();} catch (Exception e) {}
            }
        }
    };

    /** What was read: null where the relay isn't there or has nothing. */
    public static final class Learned {
        public final String capacity, dcCurve, consumption;
        /** the relay answered for the capacity and the curve, if only that it has none */
        final boolean answered;
        Learned(String capacity, String dcCurve) {this(capacity, dcCurve, null, true);}
        Learned(String capacity, String dcCurve, String consumption, boolean answered) {
            this.capacity = capacity; this.dcCurve = dcCurve; this.consumption = consumption; this.answered = answered;
        }
    }

    /** the learned capacity and DC curve, and the consumption if it's wanted; never throws (nothing read: nulls) */
    public static Learned read(Transport t, boolean consumption) {
        String capacity = ask(t, "capacity_wh"), curve = ask(t, "dc_curve");
        return new Learned(some(capacity), some(curve), consumption ? get(t, "consumption") : null, capacity != null && curve != null);
    }

    static String get(Transport t, String key) {return some(ask(t, key));}

    private static String some(String v) {return v == null || v.length() == 0 ? null : v;}

    /** the value, "" for none, null when the relay didn't answer */
    private static String ask(Transport t, String key) {
        try {
            String a = t.exchange("get " + key);
            if (a == null || !a.startsWith("ok ")) return null;
            String v = a.substring(3).trim();
            return "-".equals(v) ? "" : v;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * What the EV log gets about a status sent (RelayService: tell carplay): result, charge in
     * 0.001 %, energy Wh, capacity Wh, range km, auxiliary W, consumption factor, cold Wh/km,
     * energy on arrival Wh. -1: not known. EvDriveLog.setCarPlay reads them in this order.
     * values and auxiliaryW: VehicleSource.Snapshot's.
     */
    public static String statusLine(int rc, int[] values, double auxiliaryW, double factor, double coldWhPerKm, int arrivalWh) {
        boolean live = values[7] == 1;
        return "tell carplay " + rc + " " + (live ? values[3] : -1) + " " + (live ? values[2] : -1) + " " + values[1]
            + " " + (live ? values[4] : -1) + " " + Math.round(auxiliaryW) + " " + Math.round(factor * 1000) / 1000.0
            + " " + Math.round(coldWhPerKm * 10) / 10.0 + " " + arrivalWh;
    }

    /** sends it; nothing depends on it, so no relay is no matter */
    static void tell(Transport t, String line) {
        try {t.exchange(line);} catch (Throwable e) {}
    }
}
