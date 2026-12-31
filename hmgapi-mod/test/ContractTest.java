package com.google.android.projection.protocol;

import org.egmp.carplay.ev.app.ModelContracts;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One model, two outputs (#42): Apple's charging contract generated from what the Android
 * Auto half sends Google (SharedState.dcCurve, the 4.1 block), against the CarPlay half's
 * hand-made profiles (hmgapi-mod/test/run.sh, from the repository root):
 *  - the generated Ioniq 5 77.4 kWh contract: the same energy axis, energy_w_per_h and
 *    efficiency; the same charge powers but on the 53-80% plateau, where the Android Auto
 *    half's field fit has 135 kW and the hand-made one 160 kW (docs/ENERGY-MODEL.md, "DC
 *    plateau 160 -> 135 kW"); 10 -> 80% on a 350 kW charger within 10% of the hand-made;
 *  - at the bundled variants' capacities (58, 72.6, 84 kWh), the same axes as the variants;
 *  - the altitude numbers from the model's own mass and drivetrain loss;
 *  - Apple's ten consumption values: the profile's times the factor from what this car learned
 *    (SharedState.consumption), plus the cold, for the three cars.
 */
public final class ContractTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    /** the numbers of the first "key": [...] at or after from */
    static double[] array(String json, String key, int from) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        if (!m.find(from)) throw new IllegalArgumentException("no " + key);
        String[] p = m.group(1).split(",");
        double[] v = new double[p.length];
        for (int i = 0; i < p.length; i++) v[i] = Double.parseDouble(p[i].trim());
        return v;
    }

    static double number(String json, String key, int from) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9.eE+-]+)").matcher(json);
        if (!m.find(from)) throw new IllegalArgumentException("no " + key);
        return Double.parseDouble(m.group(1));
    }

    /** minutes from SOC a to b on a chargerW charger: charger-side power min(charger, curve), at CHARGE_ETA */
    static double minutes(double[] axisWh, double[] curveW, double chargerW, double a, double b) {
        double cap = axisWh[axisWh.length - 1], s = 0, step = 10;
        for (double e = a * cap; e < b * cap; e += step) {
            double x = e + step / 2, p = curveW[curveW.length - 1];
            for (int i = 1; i < axisWh.length; i++) {
                if (x <= axisWh[i]) {
                    p = curveW[i - 1] + (curveW[i] - curveW[i - 1]) * (x - axisWh[i - 1]) / (axisWh[i] - axisWh[i - 1]);
                    break;
                }
            }
            s += 3600.0 * step / (Math.min(chargerW, p) * EvModelTemplate.CHARGE_ETA);
        }
        return s / 60;
    }

    /** RelayService.State in memory, and one request to it; package-private there */
    static Object relayState() throws Exception {
        java.lang.reflect.Constructor<?> c = Class.forName("dev.egmp.aaev.RelayService$State").getDeclaredConstructor(java.io.File.class);
        c.setAccessible(true);
        return c.newInstance((Object) null);
    }

    static String relay(Object state, String request) throws Exception {
        java.lang.reflect.Method m = Class.forName("dev.egmp.aaev.RelayService").getDeclaredMethod("stateAnswer", state.getClass(), String.class, String[].class, long.class);
        m.setAccessible(true);
        return (String) m.invoke(null, state, request, request.split("\\s+"), android.os.SystemClock.elapsedRealtime());
    }

    public static void main(String[] args) throws Exception {
        String i5 = new String(Files.readAllBytes(Paths.get("carplay/vehicles/hyundai/ioniq-5/profiles.json")), "UTF-8");
        int top = i5.indexOf("\"charging_contract\"");
        double[] handAxis = array(i5, "vehicle_energy_axis_wh", top);
        double[] handW = array(i5, "vehicle_charge_axis_w", top);
        double[] handWph = array(i5, "energy_w_per_h", top);
        double handEff = number(i5, "efficiency_factor", top);

        // what the Android Auto half sends Google at the reference pack, nothing learned
        String dc = SharedState.dcCurve(EvModelTemplate.CAPACITY_WH, null);
        String gen = ModelContracts.charging(EvModelTemplate.CAPACITY_WH, dc, handWph, 77400, handEff);
        double[] genAxis = array(gen, "vehicle_energy_axis_wh", 0);
        double[] genW = array(gen, "vehicle_charge_axis_w", 0);
        double[] genWph = array(gen, "energy_w_per_h", 0);
        check("generated 77.4 kWh contract: the hand-made energy axis", java.util.Arrays.equals(genAxis, handAxis));
        check("... the hand-made energy_w_per_h (left as today)", java.util.Arrays.equals(genWph, handWph));
        check("... efficiency_factor 0.95, the model's CHARGE_ETA too", number(gen, "efficiency_factor", 0) == handEff
                && handEff == EvModelTemplate.CHARGE_ETA);
        int same = 0;
        StringBuilder diff = new StringBuilder();
        for (int i = 0; i < genW.length; i++) {
            if (genW[i] == handW[i]) {
                same++;
            } else {
                diff.append(' ').append((int) genAxis[i]).append(" Wh: ").append((int) genW[i]).append(" vs ").append((int) handW[i]);
            }
        }
        System.out.println("      charge powers that differ from the hand-made:" + diff);
        check("... charge powers: 9 of 11 the same", same == 9);
        check("... the two that differ are the 53-80% plateau, 135 kW (field fit) against 160 kW",
                genW[3] == 135000 && genW[4] == 135000 && handW[3] == 160000 && handW[4] == 160000);
        double tGen = minutes(genAxis, genW, 350000, 0.10, 0.80), tHand = minutes(handAxis, handW, 350000, 0.10, 0.80);
        System.out.println("      10->80% on 350 kW: generated " + Math.round(tGen * 10) / 10.0 + " min, hand-made "
                + Math.round(tHand * 10) / 10.0 + " min");
        check("... 10->80% on a 350 kW charger within 10% of the hand-made", Math.abs(tGen - tHand) / tHand < 0.10);
        double t2Gen = minutes(genAxis, genW, 350000, 0.80, 1.0), t2Hand = minutes(handAxis, handW, 350000, 0.80, 1.0);
        check("... 80->100%: the same (same taper)", Math.abs(t2Gen - t2Hand) < 0.05);

        // the bundled capacity variants: the same axes from the learned capacity
        int cp = i5.indexOf("\"capacity_profiles\"");
        for (int cap : new int[] {58000, 72600, 84000}) {
            int at = i5.indexOf("\"" + cap + "\"", cp);
            double[] vAxis = array(i5, "vehicle_energy_axis_wh", at), vWph = array(i5, "energy_w_per_h", at);
            String g = ModelContracts.charging(cap, SharedState.dcCurve(cap, null), handWph, 77400, handEff);
            double[] gAxis = array(g, "vehicle_energy_axis_wh", 0), gWph = array(g, "energy_w_per_h", 0);
            double worstAxis = 0, worstWph = 0;
            for (int i = 0; i < gAxis.length; i++) worstAxis = Math.max(worstAxis, Math.abs(gAxis[i] - vAxis[i]));
            for (int i = 0; i < gWph.length; i++) worstWph = Math.max(worstWph, Math.abs(gWph[i] - vWph[i]));
            check(cap + " Wh: the bundled variant's energy axis (within 1 Wh: " + worstAxis + ")", worstAxis <= 1);
            check(cap + " Wh: the bundled variant's energy_w_per_h (within 2 Wh: " + worstWph + ")", worstWph <= 2);
        }

        // a learned curve and capacity, as SharedState hands them over
        float[] learned = ChargeCurve.model();
        for (int i = 0; i < learned.length; i++) learned[i] *= 0.9f;
        String g = ModelContracts.charging(62943, SharedState.dcCurve(62943, learned), handWph, 77400, handEff);
        check("a learned curve at a learned capacity: ends at it, 0.9x the powers",
                array(g, "vehicle_energy_axis_wh", 0)[10] == 62943 && array(g, "vehicle_charge_axis_w", 0)[1] == 211500);

        // altitude from the same model
        String py = new String(Files.readAllBytes(Paths.get("tools/build_ioniq5_model.py")), "UTF-8");
        Matcher mass = Pattern.compile("(?m)^MASS_KG = (\\d+)").matcher(py);
        check("ModelContracts.MASS_KG is the model's (build_ioniq5_model.py)", mass.find() && Double.parseDouble(mass.group(1)) == ModelContracts.MASS_KG);
        check("ModelContracts.DRIVE_LOSS is the model's (EvModelTemplate.DL_FRACTION)", (float) ModelContracts.DRIVE_LOSS == EvModelTemplate.DL_FRACTION);
        double up = ModelContracts.altitudeGainWhPerM(ModelContracts.MASS_KG, ModelContracts.DRIVE_LOSS);
        double down = ModelContracts.altitudeLossWhPerM(ModelContracts.MASS_KG, ModelContracts.DRIVE_LOSS);
        System.out.println("      altitude: " + up + " Wh/m up, " + down + " Wh/m back down (the profiles' copied: 6.42, 4.33)");
        check("altitude gain 6.35 Wh/m, loss 5.63 Wh/m", up == 6.35 && down == 5.63);

        // the consumption values: what the Android Auto half shares, through to the ten values
        String[][] cars = {{"hyundai/ioniq-5", "NEEV", "1.005", "0.981", "203.2"}, {"hyundai/ioniq-6", "CEEV", "1.13", "1.009", "184.3"},
                {"kia/ev6", "CVEV", "0.88", "0.9", "177.0"}};
        for (String[] car : cars) {
            String p = new String(Files.readAllBytes(Paths.get("carplay/vehicles/" + car[0] + "/profiles.json")), "UTF-8");
            double[] bundled = array(p, "vehicle_consumption_values_wh_per_m", 0);
            int i = EvModelSender.carIndex(car[1]);
            float a = EvModelTemplate.CAR_ROAD_A_N[i], c = EvModelTemplate.CAR_ROAD_C_N[i];
            double r = Double.parseDouble(car[2]);
            double[] v = ModelContracts.parseConsumption(SharedState.consumption(a, c, new double[] {41 * r, 41}, 1f, 20));
            double f = ModelContracts.consumptionFactor(v[0], (int) v[1], bundled);
            double[] sent = ModelContracts.consumptionValues(bundled, f, v[2]);
            System.out.println("      " + car[1] + " at " + r + " after 41 stretches: x " + Math.round(f * 1000) / 1000.0 + ", 100 km/h "
                    + Math.round(bundled[5] * 10000) / 10.0 + " -> " + Math.round(sent[5] * 10000) / 10.0 + " Wh/km");
            check(car[1] + ": level " + v[0] + " Wh/km (docs/ENERGY-MODEL.md)", v[0] == Double.parseDouble(car[4]));
            check(car[1] + ": factor " + car[3], Math.abs(f - Double.parseDouble(car[3])) < 0.0006);
            // nothing learned, mild: the values as they are
            v = ModelContracts.parseConsumption(SharedState.consumption(a, c, null, 1f, 20));
            check(car[1] + ": nothing learned: factor 1, no cold", ModelContracts.consumptionFactor(v[0], (int) v[1], bundled) == 1 && v[2] == 0);
            // the cold: the same Wh/km on every value, and never refused
            v = ModelContracts.parseConsumption(SharedState.consumption(a, c, null, 1f, -7));
            sent = ModelContracts.consumptionValues(bundled, 1, v[2]);
            boolean same7 = v[2] > 45 && v[2] < 49;
            for (int k = 0; k < sent.length; k++) same7 &= Math.abs(sent[k] - bundled[k] - v[2] / 1000) < 0.00001;
            check(car[1] + ": -7 C adds " + v[2] + " Wh/km to each", same7);
            v = ModelContracts.parseConsumption(SharedState.consumption(a, c, new double[] {60, 30}, 1.3f, -40));
            f = ModelContracts.consumptionFactor(v[0], (int) v[1], bundled);
            check(car[1] + ": the most there can be is still taken", f <= 1.3 && ModelContracts.consumptionValues(bundled, f, v[2])[9] < 0.9);
        }

        // both ways through the relay service itself: what one half writes, the other reads
        final Object state = relayState();
        org.egmp.carplay.ev.app.RelayState.Transport wire = new org.egmp.carplay.ev.app.RelayState.Transport() {
            public String exchange(String request) throws Exception {
                return relay(state, request);
            }
        };
        String share = SharedState.consumption(190f, 0.4f, new double[] {41 * 1.005, 41}, 1.003f, -7);
        check("the relay keeps consumption", "ok".equals(relay(state, "put consumption " + share)));
        org.egmp.carplay.ev.app.RelayState.Learned got = org.egmp.carplay.ev.app.RelayState.read(wire, true);
        check("... and the CarPlay half reads what was shared: " + got.consumption, share.equals(got.consumption) && got.capacity == null);
        check("... only if it wants it", org.egmp.carplay.ev.app.RelayState.read(wire, false).consumption == null);
        String told = org.egmp.carplay.ev.app.RelayState.statusLine(0, new int[] {0, 77400, 57300, 74000, 312, 0, 421, 1, 1}, 325, 0.98114, 47.7, 21000);
        check("the relay takes the status: " + told, "ok".equals(relay(state, told)));
        SharedState.hearCarPlay(new Relay.Transport() {
            public String exchange(String request) throws Exception {
                return relay(state, request);
            }
        });
        String logged = EvLogger.csvRow(EvDriveLog.buildRow(EvCar.now())).trim();
        check("... and the EV log has it: " + logged, logged.endsWith(",0,74.0,57300,77400,312,325,0.981,47.7,21000"));
        double[] i5v = array(i5, "vehicle_consumption_values_wh_per_m", 0);
        double level = 1.13 * 209.08;
        check("a few stretches move it a little", Math.abs(ModelContracts.consumptionFactor(level, 1, i5v) - (20 + 1.13) / 21) < 0.0001);
        check("... many nearly all the way", ModelContracts.consumptionFactor(level, 2000, i5v) > 1.128);
        check("down 10% at most, up 30%", ModelContracts.consumptionFactor(90, 500, i5v) == 0.9 && ModelContracts.consumptionFactor(500, 500, i5v) == 1.3);
        for (String bad : new String[] {null, "", "2 - 0 0 -", "1 - 0 0", "1 - 3 0 -", "1 0 3 0 -", "1 x 3 0 -", "1 200 -1 0 -", "1 - 0 -5 3",
                "1 - 0 271 -40", "1 NaN 3 0 -", "1 - 0 NaN 3", "1 200 3 0 - 5"}) {
            boolean refused = false;
            try {
                ModelContracts.parseConsumption(bad);
            } catch (IllegalArgumentException e) {
                refused = true;
            }
            check("refused: \"" + bad + "\"", refused);
        }
        for (double[] b : new double[][] {{0.02}, {0.95}, {Double.NaN}}) {
            boolean refused = false;
            try {
                ModelContracts.consumptionValues(b, 1, 0);
            } catch (IllegalArgumentException e) {
                refused = true;
            }
            check("a value of " + b[0] + " Wh/m is refused", refused);
        }

        System.out.println("ContractTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
