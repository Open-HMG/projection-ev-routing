package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Host test for what GPM hands the relay service (hmgapi-mod/test/run.sh):
 *  - SharedState: the DC curve as Maps gets it (block 4.1), and the requests that bring
 *    the relay's copy up to date: only changes, a forget once, a relay that isn't up;
 *  - consumption: what Apple Maps' figures are adjusted by, learned and cold (the cold with
 *    nothing else running too), and what the CarPlay half tells, handed to the EV log;
 *  - Precond.SharedJournal: the local journal still decides, the relay's copy is best
 *    effort, and a copy left by an earlier process makes the next one cancel.
 */
public final class SharedStateTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    /** the relay service: records the requests, answers ok (or nothing while down) */
    static final class Relay1 implements Relay.Transport {
        final List<String> got = new ArrayList<String>();
        boolean down;
        String journal = "0";

        @Override
        public String exchange(String request) throws Exception {
            if (down) {
                throw new java.io.IOException("connection refused");
            }
            got.add(request);
            if ("journal".equals(request)) {
                return "ok " + journal;
            }
            if (request.startsWith("journal ")) {
                journal = request.substring(8);
            }
            return "ok";
        }
    }

    static final class MemJournal implements PrecondCore.Journal {
        boolean owned, broken;

        public boolean pending() throws Exception {
            if (broken) {
                throw new IllegalStateException("no files dir");
            }
            return owned;
        }

        public void set(boolean o) throws Exception {
            if (broken) {
                throw new IllegalStateException("no files dir");
            }
            owned = o;
        }
    }

    /** the car's battery packet (outside temperature raw), answered at once, and how often it was asked for */
    static final class Packet extends com.hkmc.cluster.NavigationCluster {
        final com.hkmc.cluster.NavigationClusterListener listener;
        int asked, raw;

        Packet(int raw) throws Exception {
            super(null);
            this.raw = raw;
            listener = (com.hkmc.cluster.NavigationClusterListener) field("sNavListener").get(null);
        }

        @Override
        public void requestBatteryInfoReq() {
            asked++;
            listener.onHandleBatteryInfoResp(new int[] {0, 5, 20000, 0, raw, 0, 300, 0});
        }
    }

    static java.lang.reflect.Field field(String name) throws Exception {
        java.lang.reflect.Field f = EvCar.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /**
     * The cold with nobody else asking the car for the temperature: "EV logs" and "Learn this
     * car" off and no Android Auto session (nothing of theirs runs in this test).
     */
    static void coldAlone() throws Exception {
        Packet car = new Packet(66);   // 66 * 0.5 - 40 = -7 C
        field("sNavCluster").set(null, car);
        Relay1 relay = new Relay1();
        long due = EvCar.now() + SharedState.PERIOD_MS;
        check("no CarPlay half: the car isn't asked", SharedState.turn(due, relay) == due && car.asked == 0);
        HmgApiEntry.sCarPlay = new HmgApiEntry();
        try {
            ModTest.settings("ev_log", false, "model_learning", false, "carplay_learned_consumption", false);
            check("its setting off: not asked either, nor what CarPlay told (no log)",
                    SharedState.turn(due, relay) == due && car.asked == 0 && relay.got.isEmpty());
            ModTest.settings("ev_log", false, "model_learning", false);
            check("log and learning off: asked before the first round", !HmgApiEntry.evRowsOn()
                    && SharedState.turn(due, relay) == due && car.asked == 1 && relay.got.isEmpty());
            check("... so the round has the cold", SharedState.turn(EvCar.now(), relay) > EvCar.now()
                    && relay.got.contains("put consumption 1 - 0 47.6 -7"));
            ModTest.settings("ev_log", true);
            relay.got.clear();
            SharedState.turn(due, relay);
            check("log on: what CarPlay told is asked for, between rounds", relay.got.toString().equals("[hear carplay]"));
            check("the car asked no more often than pollNav allows", car.asked == 1);
        } finally {
            HmgApiEntry.sCarPlay = null;
            HmgApiEntry.sMod = null;
            field("sNavCluster").set(null, null);
            field("sNavPolledAt").setLong(null, 0);
            field("sNavPacketAt").setLong(null, 0);
            SharedState.resetForTest();
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- the DC curve Maps gets
        String model = SharedState.dcCurve(EvModelTemplate.CAPACITY_WH, null);
        StringBuilder want = new StringBuilder();
        for (int i = 0; i < EvModelTemplate.CURVE_WH.length; i++) {
            want.append(i > 0 ? " " : "").append(EvModelTemplate.CURVE_WH[i]).append(':').append(EvModelTemplate.CURVE_W[i]);
        }
        check("dc_curve at the reference pack is the model's 4.1: " + model, model.equals(want.toString()));
        String[] p = SharedState.dcCurve(62943, null).split(" ");
        check("11 points", p.length == 11);
        check("scaled to the learned capacity: ends at it", p[10].equals("62943:12000") && p[0].equals("0:230000"));
        check("scaled as the sender rounds (scaleTemplate): 20000 Wh -> 16264", p[1].equals("16264:235000"));
        float[] learned = ChargeCurve.model();
        for (int i = 0; i < learned.length; i++) learned[i] *= 0.8f;
        check("a learned curve's powers", SharedState.dcCurve(EvModelTemplate.CAPACITY_WH, learned).startsWith("0:184000 20000:188000"));
        check("shareable: numbers only", SharedState.shareable("62900 1") && SharedState.shareable(model)
                && !SharedState.shareable("1;rm -rf") && !SharedState.shareable("") && !SharedState.shareable(null));

        // ---- requests: only what changed
        SharedState.resetForTest();
        Relay1 relay = new Relay1();
        Map<String, String> now = new LinkedHashMap<String, String>();
        now.put("capacity_wh", "62900 1");
        now.put("road_scale", null);
        now.put("charge_curve", null);
        now.put("dc_curve", model);
        check("the first round: puts what there is, forgets what there isn't (a copy from before learning was turned off)",
                SharedState.sync(now, relay) == 5 && relay.got.toString().equals("[put capacity_wh 62900 1, forget road_scale, forget charge_curve, put dc_curve " + model + ", forget consumption]"));
        relay.got.clear();
        check("nothing changed: nothing sent", SharedState.sync(now, relay) == 0 && relay.got.isEmpty());
        now.put("road_scale", "18.9 20");
        check("one change: one put", SharedState.sync(now, relay) == 1 && relay.got.toString().equals("[put road_scale 18.9 20]"));
        relay.got.clear();
        now.put("capacity_wh", null);
        relay.down = true;
        check("relay down: nothing sent, nothing thrown", SharedState.sync(now, relay) == 0);
        relay.down = false;
        check("... sent at the next round", SharedState.sync(now, relay) == 1 && relay.got.toString().equals("[forget capacity_wh]"));
        relay.got.clear();
        check("... and forgotten only once", SharedState.sync(now, relay) == 0 && relay.got.isEmpty());
        Relay.Transport refusing = new Relay.Transport() {
            public String exchange(String r) {
                return "err bad value for dc_curve";
            }
        };
        now.put("dc_curve", "0:1");
        check("refused: not counted as sent", SharedState.sync(now, refusing) == 0);
        check("... so it's sent again", SharedState.sync(now, relay) == 1 && relay.got.toString().equals("[put dc_curve 0:1]"));
        relay.got.clear();
        Relay.Transport oneRefused = new Relay.Transport() {
            public String exchange(String r) throws Exception {
                return r.startsWith("put road_scale") ? "err can't write road_scale" : relay.exchange(r);
            }
        };
        now.put("road_scale", "19.1 21");
        now.put("dc_curve", model);
        check("one key refused: the keys after it are still sent", SharedState.sync(now, oneRefused) == 1
                && relay.got.toString().equals("[put dc_curve " + model + "]"));
        relay.got.clear();
        check("... and the refused one is asked again next round", SharedState.sync(now, relay) == 1
                && relay.got.toString().equals("[put road_scale 19.1 21]"));

        // ---- the consumption Apple Maps' figures are adjusted by
        float a5 = 190f, c5 = 0.4f;   // the Ioniq 5's road load
        check("nothing learned, no temperature: " + SharedState.consumption(a5, c5, null, 1f, Integer.MIN_VALUE),
                "1 - 0 0.0 -".equals(SharedState.consumption(a5, c5, null, 1f, Integer.MIN_VALUE)));
        check("nothing learned, mild", "1 - 0 0.0 15".equals(SharedState.consumption(a5, c5, null, 1f, 15)));
        String cold = SharedState.consumption(a5, c5, new double[] {41 * 1.005, 41}, 1.003f, -7);
        check("41 stretches at 1.005, -7 C: " + cold, cold.equals("1 203.2 41 47.7 -7"));
        check("... which the relay takes", SharedState.shareable(cold));
        // the level is Google's model: the same loss terms, by hand at one speed's worth of road load
        double v = 120 / 3.6, one = ((a5 + c5 * v * v) * 1.06 + 300 / v + 40) / 3.6;
        check("level near the 120 km/h value of the same model: " + one, Math.abs(SharedState.levelWhPerKm(1, a5, c5) - one) < 2);
        check("... and it moves with the raw mean, not the damped scale",
                SharedState.levelWhPerKm(1.3, a5, c5) > 1.25 * SharedState.levelWhPerKm(1, a5, c5));
        // the coldest and highest it can say stays under what the CarPlay half takes
        check("the coldest, at the highest scale: " + SharedState.consumption(a5, c5, null, RoadLearn.SCALE_MAX, -40),
                "1 - 0 259.9 -40".equals(SharedState.consumption(a5, c5, null, RoadLearn.SCALE_MAX, -40)));
        SharedState.resetForTest();
        check("no temperature yet: none", SharedState.coldC(Float.NaN) == Integer.MIN_VALUE);
        check("the first one", SharedState.coldC(5.4f) == 5);
        check("2 C away: held", SharedState.coldC(3f) == 5 && SharedState.coldC(7f) == 5);
        check("3 C away: taken", SharedState.coldC(2f) == 2);
        check("unreadable: the last one", SharedState.coldC(Float.NaN) == 2);
        SharedState.resetForTest();
        check("shared with the rest", "1 - 0 0.0 -".equals(SharedState.current().get("consumption")));
        coldAlone();

        // ---- what the CarPlay half tells, to the EV log
        final String[] said = {"ok 4 0 74000 57300 77400 312 325 0.981 45.9 -1"};
        Relay.Transport hears = new Relay.Transport() {
            public String exchange(String r) throws Exception {
                if (!"hear carplay".equals(r) || said[0] == null) {
                    throw new java.io.IOException(r);
                }
                return said[0];
            }
        };
        int cp = EvDriveLog.column("cp_result"), age = 4000;
        SharedState.hearCarPlay(hears);
        long at = EvCar.now();
        Object[] row = EvDriveLog.buildRow(at);
        check("cp_* from hear carplay", Integer.valueOf(0).equals(row[cp]) && Float.valueOf(74).equals(row[cp + 1])
                && Integer.valueOf(57300).equals(row[cp + 2]) && Float.valueOf(0.981f).equals(row[cp + 6]) && row[cp + 8] == null);
        check("... aged from when it was told, not heard", EvDriveLog.buildRow(at + 30000 - age - 2000)[cp] != null
                && EvDriveLog.buildRow(at + 30000 - age + 1)[cp] == null);
        for (String bad : new String[] {"ok -", "err unknown request", "ok 0 1 2", "ok 0 x 1 1 1 1 1 1 1 1", null}) {
            said[0] = bad;
            SharedState.hearCarPlay(hears);
            check("\"" + bad + "\": the last one stays until it runs out", EvDriveLog.buildRow(at)[cp] != null);
        }

        // ---- the journal: local decides, the relay keeps a copy
        MemJournal local = new MemJournal();
        Relay1 r2 = new Relay1();
        Precond.SharedJournal j = new Precond.SharedJournal(local, r2);
        check("nothing pending", !j.pending());
        j.set(true);
        check("owned: recorded here and copied to the relay", local.owned && "1".equals(r2.journal));
        j.set(false);
        check("released: both cleared", !local.owned && "0".equals(r2.journal));
        r2.journal = "1";
        check("a copy left by an earlier process: pending (the next process cancels, never starts)", j.pending());
        r2.down = true;
        j.set(true);
        check("relay down: the local journal still records, nothing thrown", local.owned);
        check("relay down: pending is the local journal", j.pending());
        j.set(false);
        check("relay down: released locally", !local.owned && !j.pending());
        local.broken = true;
        boolean threw = false;
        try {
            j.pending();
        } catch (Exception e) {
            threw = true;
        }
        check("no files dir: still throws (no automatic start), as before", threw);

        // the capacity is learned from the logger's rows outside an Android Auto session too
        check("nominal before anything is learned", EvModelSender.capacityWh() == EvModelTemplate.CAPACITY_WH);
        EvModelSender.learnCapacityRow(150, 47000);   // 75% shown, 47 kWh available, no session
        check("learned from a row outside a session: " + EvModelSender.capacityWh(), EvModelSender.capacityWh() == 63200);
        check("... so dc_curve follows it", SharedState.current().get("dc_curve").endsWith(" 63200:12000"));
        Map<String, String> shared = SharedState.current();
        check("capacity_wh is the Wh Maps gets, as the curve ends: " + shared.get("capacity_wh"), "63200 1".equals(shared.get("capacity_wh")));
        boolean takes;
        try {
            org.egmp.carplay.ev.app.ModelContracts.parseCurve(shared.get("dc_curve"),
                    org.egmp.carplay.ev.app.ModelContracts.capacity(shared.get("capacity_wh")));
            takes = true;
        } catch (IllegalArgumentException e) {
            takes = false;
        }
        check("... so the CarPlay half takes the curve with it", takes);
        EvModelSender.learnCapacityRow(150, 47030);   // a sample that moves the estimate less than 100 Wh
        shared = SharedState.current();
        check("an estimate between hundreds: both still the same Wh", shared.get("capacity_wh").startsWith(EvModelSender.capacityWh() + " ")
                && shared.get("dc_curve").endsWith(" " + EvModelSender.capacityWh() + ":12000"));

        System.out.println("SharedStateTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
