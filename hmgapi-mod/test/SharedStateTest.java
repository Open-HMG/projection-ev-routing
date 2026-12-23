package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Host test for what GPM hands the relay service (hmgapi-mod/test/run.sh):
 *  - SharedState: the DC curve as Maps gets it (block 4.1), and the requests that bring
 *    the relay's copy up to date: only changes, a forget once, a relay that isn't up;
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
                SharedState.sync(now, relay) == 4 && relay.got.toString().equals("[put capacity_wh 62900 1, forget road_scale, forget charge_curve, put dc_curve " + model + "]"));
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
