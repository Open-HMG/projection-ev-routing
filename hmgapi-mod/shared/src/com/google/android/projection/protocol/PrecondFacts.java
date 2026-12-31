package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What a phone's navigation says about its route, as the one line the mod's halves send the
 * relay service (docs/PRECONDITIONING.md). Each line is the whole picture, so a lost or
 * dropped one costs nothing once the next comes.
 *
 *   facts 1 &lt;aa|cp&gt; &lt;sid&gt; &lt;seq&gt; &lt;rt&gt; &lt;guide&gt; &lt;t&gt; &lt;stops&gt; &lt;rems&gt;
 *     sid    the phone session: a random unsigned decimal
 *     seq    rises with every line of the session
 *     rt     the route's number in the session, one more each time guidance begins
 *     guide  0 ended, 1 active, 2 rerouting, locating or a state we don't know
 *     t      elapsedRealtime of the phone's last real update while active
 *     stops  "-" (none named), or up to 12 of &lt;station 0|1&gt;:&lt;kW|-&gt;:&lt;departWh|-&gt;:&lt;chargeS|-&gt;:&lt;key hex&gt;
 *     rems   "-" (not known), or up to 12 of &lt;m|-&gt;:&lt;s|-&gt;, in the same order
 *
 * key tells one stop from the next (a hash of Maps' address, the iPhone half's stop count);
 * it and sid are never logged. Pure Java.
 */
final class PrecondFacts {
    static final int ENDED = 0, ACTIVE = 1, REROUTING = 2;
    static final int MAX_LINE = 900, MAX_STOPS = 12;
    private static final Pattern LINE = Pattern.compile("[0-9a-z:, -]{1," + MAX_LINE + "}");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,19}");
    private static final Pattern SID = Pattern.compile("[0-9]{1,20}");
    private static final Pattern KEY = Pattern.compile("[0-9a-f]{1,8}");

    String src = "aa";
    String sid = "0";
    long seq;
    int rt;
    int guide;
    long t;
    List<NavProto.Destination> stops = new ArrayList<NavProto.Destination>();
    List<NavProto.Remaining> rems = new ArrayList<NavProto.Remaining>();

    String line() {
        return "facts 1 " + src + ' ' + sid + ' ' + seq + ' ' + rt + ' ' + guide + ' ' + t + ' '
                + stops(stops) + ' ' + rems(rems);
    }

    static String stops(List<NavProto.Destination> stops) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < stops.size() && i < MAX_STOPS; i++) {
            NavProto.Destination d = stops.get(i);
            b.append(i > 0 ? "," : "").append(d.hasStation ? "1:" : "0:").append(number(d.maxPowerKw)).append(':')
                    .append(number(d.departureWh)).append(':').append(number(d.chargeSeconds)).append(':')
                    .append(Integer.toHexString(d.key));
        }
        return b.length() == 0 ? "-" : b.toString();
    }

    static String rems(List<NavProto.Remaining> rems) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < rems.size() && i < MAX_STOPS; i++) {
            NavProto.Remaining r = rems.get(i);
            b.append(i > 0 ? "," : "").append(number(r.meters)).append(':').append(number(r.seconds));
        }
        return b.length() == 0 ? "-" : b.toString();
    }

    private static String number(int v) {
        return v < 0 ? "-" : String.valueOf(v);
    }

    /** Throws IllegalArgumentException (never with the line in it) for anything but such a line. */
    static PrecondFacts parse(String line) {
        need(line != null && LINE.matcher(line).matches(), "characters or length");
        String[] w = line.split(" ", -1);
        need(w.length == 10 && "facts".equals(w[0]) && "1".equals(w[1]), "fields");
        PrecondFacts f = new PrecondFacts();
        f.src = w[2];
        need("aa".equals(f.src) || "cp".equals(f.src), "source");
        f.sid = w[3];
        need(SID.matcher(f.sid).matches(), "session");
        f.seq = number(w[4], Long.MAX_VALUE);
        f.rt = (int) number(w[5], Integer.MAX_VALUE);
        f.guide = (int) number(w[6], REROUTING);
        f.t = number(w[7], Long.MAX_VALUE);
        if (!"-".equals(w[8])) {
            String[] each = w[8].split(",", -1);
            need(each.length <= MAX_STOPS, "stops");
            for (int i = 0; i < each.length; i++) {
                String[] p = each[i].split(":", -1);
                need(p.length == 5 && KEY.matcher(p[4]).matches(), "stop");
                f.stops.add(new NavProto.Destination(i, number(p[0], 1) == 1, orUnknown(p[2]), orUnknown(p[3]),
                        orUnknown(p[1]), (int) Long.parseLong(p[4], 16)));
            }
        }
        if (!"-".equals(w[9])) {
            String[] each = w[9].split(",", -1);
            need(each.length <= MAX_STOPS, "remaining");
            for (String e : each) {
                String[] p = e.split(":", -1);
                need(p.length == 2, "remaining");
                f.rems.add(new NavProto.Remaining(orUnknown(p[0]), orUnknown(p[1])));
            }
        }
        return f;
    }

    private static int orUnknown(String s) {
        return "-".equals(s) ? -1 : (int) number(s, Integer.MAX_VALUE);
    }

    private static long number(String s, long max) {
        need(NUMBER.matcher(s).matches(), "number");
        long v;
        try {
            v = Long.parseLong(s);
        } catch (NumberFormatException e) {
            v = -1;   // 19 digits can be more than a long
        }
        need(v >= 0 && v <= max, "number");
        return v;
    }

    private static void need(boolean ok, String what) {
        if (!ok) {
            throw new IllegalArgumentException("facts: " + what);
        }
    }
}
