package org.egmp.carplay.ev.app;

import java.util.Arrays;
import java.util.Random;

/**
 * An iPhone for CpFactsContractTest, seen through the CarPlay half's own NextStop.Feed (in
 * its package, since that isn't public): what NativeBridge.nextStopRead gives for a route,
 * and poll() every 5 s, as NextStop's thread does it.
 */
public final class CpPhone {
    /** where the feed's lines go, and its answers come from */
    public interface Relay {
        String exchange(String line) throws Exception;
    }

    /** what the feed logs and shows */
    public interface Screen {
        void log(String line);

        void notice(String text);
    }

    public static final String SETTING_OFF_NOTICE = NextStop.SETTING_OFF_NOTICE;
    /** Apple's states and stop types, as NextStop reads them */
    public static final int NONE = 0, GUIDING = 1, ARRIVED = 2, REROUTING = 5;
    public static final int HAND_PICKED = 1, PERHAPS = 2, EXPECTED = 3;

    /** what is read next; a test may set any field */
    public final int[] read = new int[NextStop.INTS];
    private final NextStop.Feed feed;

    public CpPhone(final Relay relay, final Screen screen, long seed) {
        feed = new NextStop.Feed(new RelayState.Transport() {
            @Override
            public String exchange(String line) throws Exception {
                return relay.exchange(line);
            }
        }, new Random(seed), new NextStop.Feed.Out() {
            @Override
            public void log(String line) {
                screen.log(line);
            }

            @Override
            public void notice(String text) {
                screen.notice(text);
            }
        });
        nothing();
        read[NextStop.UPDATES] = 0;
        read[NextStop.GEN] = 1;
    }

    /** no route; an update all the same */
    private void nothing() {
        int updates = read[NextStop.UPDATES], gen = read[NextStop.GEN], ends = read[NextStop.ENDS];
        Arrays.fill(read, 0);
        read[0] = 2;
        for (int i : new int[] {NextStop.STATE, NextStop.TYPE, NextStop.METRES, NextStop.SECONDS, NextStop.ARRIVAL_WH,
                NextStop.DEPARTURE_WH, NextStop.FINAL_WH}) {
            read[i] = -1;
        }
        Arrays.fill(read, NextStop.LIST, NextStop.INTS, -1);
        read[NextStop.UPDATES] = updates + 1;
        read[NextStop.GEN] = gen;
        read[NextStop.ENDS] = ends;
    }

    /** the phone names another next stop: a new number, and no distance until it sends one */
    public CpPhone stop(int type, int dcWatts) {
        int state = read[NextStop.STATE];
        nothing();
        read[NextStop.GEN]++;
        read[NextStop.KNOWN] = 1;
        read[NextStop.STATE] = state <= 0 ? GUIDING : state;
        read[NextStop.TYPE] = type;
        read[NextStop.DC_WATTS] = dcWatts;
        return this;
    }

    public CpPhone at(int metres, int seconds) {
        read[NextStop.UPDATES]++;
        read[NextStop.METRES] = metres;
        read[NextStop.SECONDS] = seconds;
        return this;
    }

    public CpPhone state(int state) {
        read[NextStop.UPDATES]++;
        read[NextStop.STATE] = state;
        return this;
    }

    /**
     * a message with nothing in it that rg_parse.c reads: it doesn't count as an update there
     * (carplay/tests/rg_host_test.c), whatever else it leaves behind
     */
    public CpPhone unknown() {
        read[NextStop.ODD] ^= 1 << 7;
        return this;
    }

    public void end() {
        nothing();
        read[NextStop.STATE] = NONE;
        read[NextStop.GEN]++;
        read[NextStop.ENDS]++;
    }

    public void poll(long now) {
        feed.poll(read.clone(), now);
    }

    /** unplugged */
    public void gone() {
        feed.bye();
        nothing();
        read[NextStop.UPDATES] = 0;
    }

    /** anything at all in the fields NextStop reads */
    public void random(Random r) {
        for (int i = 0; i < read.length; i++) {
            read[i] = r.nextInt(4) == 0 ? r.nextInt() : r.nextInt(8) - 1;
        }
        read[NextStop.DC_WATTS] = r.nextInt(2000001);
        read[NextStop.STATIONS] = r.nextInt(5);
        for (int i : new int[] {NextStop.METRES, NextStop.SECONDS, NextStop.DEPARTURE_WH}) {
            read[i] = r.nextInt(5) == 0 ? -1 : r.nextInt(Integer.MAX_VALUE);
        }
    }
}
