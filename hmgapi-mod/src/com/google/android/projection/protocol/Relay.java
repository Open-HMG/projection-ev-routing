package com.google.android.projection.protocol;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * GPM's side of the link to this mod's "relay" service (service/RelayService): Precond
 * tells it the route Google Maps guides on (HMG-API's vehicle commands are answered only
 * for a mod's own service or app, never for code inside another app's process), and
 * SharedState what the mod has learned.
 *
 * One line per call on the abstract socket SOCKET, one line back: "ok ..." or
 * "err ...". The service checks the caller's uid. Blocks up to TIMEOUT_MS, so never
 * called from one of GPM's own threads.
 */
final class Relay {
    private Relay() {}

    static final String SOCKET = "egmp-aa-ev.relay";
    static final int TIMEOUT_MS = 5000;

    /** one request line out, one answer line back (null: none) */
    interface Transport {
        String exchange(String request) throws Exception;
    }

    static final Transport LOCAL_SOCKET = new Transport() {
        @Override
        public String exchange(String request) throws Exception {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
                s.setSoTimeout(TIMEOUT_MS);
                OutputStream out = s.getOutputStream();
                out.write((request + "\n").getBytes("UTF-8"));
                out.flush();
                return new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine();
            } finally {
                try {
                    s.close();
                } catch (Exception e) {
                    // closed
                }
            }
        }
    };

    /** the service's socket; the host test puts a fake here */
    static volatile Transport sTransport = LOCAL_SOCKET;
}
