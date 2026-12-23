package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
/**
 * Reads what the Android Auto half has learned about the car from its relay service
 * (egmp-aa-ev's "relay": RelayService.State in hmgapi-mod/service), which answers this
 * process (com.tcc.iap2server) read-only. Without the combined mod, or before the
 * Android Auto half has run, there is nothing to read and the CarPlay half keeps its
 * bundled profiles.
 *
 *   get capacity_wh   -> ok <Wh> <1|0>   (ok - : not learned yet)
 *   get dc_curve      -> ok <Wh>:<W> ...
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

    /** What was read: both null when the relay isn't there or has nothing. */
    public static final class Learned {
        public final String capacity, dcCurve;
        Learned(String capacity, String dcCurve) {this.capacity = capacity; this.dcCurve = dcCurve;}
    }

    /** the learned capacity and DC curve; never throws (nothing read: nulls) */
    public static Learned read(Transport t) {
        return new Learned(get(t, "capacity_wh"), get(t, "dc_curve"));
    }

    static String get(Transport t, String key) {
        try {
            String a = t.exchange("get " + key);
            if (a == null || !a.startsWith("ok ")) return null;
            String v = a.substring(3).trim();
            return v.length() == 0 || "-".equals(v) ? null : v;
        } catch (Throwable e) {
            return null;
        }
    }
}
