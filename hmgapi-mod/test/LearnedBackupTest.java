package com.google.android.projection.protocol;

import java.io.File;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Host test for LearnedBackup (hmgapi-mod/test/run.sh): the backup's text and the checks a
 * restored one must pass, and what a restore may change in the learners and their files.
 *
 * With arguments it is GPM for learned-test.sh, one process per call:
 *   LearnedBackupTest gpm <files dir> <model> on|off   starts (settings, learners), then one round
 */
public final class LearnedBackupTest {
    static int passed, failed;
    static File dir;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    /** GPM's app, for its files dir; made without android.jar's constructor, which only throws */
    static final class App extends android.content.ContextWrapper {
        App() {
            super(null);
        }

        @Override
        public File getFilesDir() {
            return dir;
        }
    }

    static void app(File filesDir) throws Exception {
        dir = filesDir;
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        android.app.ActivityThread.app = (App) ((sun.misc.Unsafe) f.get(null)).allocateInstance(App.class);
    }

    static void set(Class<?> c, String field, Object v) throws Exception {
        java.lang.reflect.Field f = c.getDeclaredField(field);
        f.setAccessible(true);
        f.set(null, v);
    }

    /** a new GPM process: nothing in memory, the files as they are */
    static void restart(boolean learning) throws Exception {
        RoadLearn.resetForTest();
        ChargeLearn.resetForTest();
        set(RoadLearn.class, "sLoaded", false);
        set(ChargeLearn.class, "sLoaded", false);
        set(EvModelSender.class, "sCapacityLoaded", false);
        set(EvModelSender.class, "sCapacityEst", -1f);
        set(EvModelSender.class, "sCapacityGood", false);
        set(EvModelSender.class, "sCapacitySavedWh", -1);
        LearnedBackup.setLearning(learning);
        RoadLearn.setEnabled(learning);
        ChargeLearn.setEnabled(learning);
    }

    static void write(String name, String text) throws Exception {
        Files.write(new File(dir, name).toPath(), text.getBytes("ISO-8859-1"));
    }

    static String read(String name) throws Exception {
        File f = new File(dir, name);
        return f.isFile() ? new String(Files.readAllBytes(f.toPath()), "ISO-8859-1") : null;
    }

    static void wipe() {
        for (File f : dir.listFiles()) {
            f.delete();
        }
    }

    static final String CAP = "72431 1", ROAD = "18.42 19";
    static final String CURVE = "1.9 2;0.0 0;0.95 1;1.9 2;1.9 2;1.9 2;1.8 2;0.9 1;0.0 0;0.0 0;0.0 0";

    static Map<String, String> values(String cap, String road, String curve) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (cap != null) m.put("capacity_wh", cap);
        if (road != null) m.put("road_scale", road);
        if (curve != null) m.put("charge_curve", curve);
        return m;
    }

    /** why the text is refused, null when it isn't */
    static String refused(String text, String model) {
        try {
            LearnedBackup.parse(text, model);
            return null;
        } catch (LearnedBackup.Refused e) {
            return e.getMessage();
        }
    }

    /** one restore of text on a car holding nothing but own; the answer */
    static String restore(String text, Map<String, String> own) throws Exception {
        wipe();
        for (Map.Entry<String, String> e : own.entrySet()) {
            write(e.getKey(), e.getValue().replace(';', '\n') + "\n");
        }
        restart(true);
        write("learned_restore", text);
        LearnedBackup.sync("NEEV", true);
        check("the handed-over file is gone after the answer", read("learned_restore") == null);
        return read("learned_restored").trim();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && "gpm".equals(args[0])) {
            app(new File(args[1]));
            boolean on = "on".equals(args[3]);
            restart(on);
            LearnedBackup.sync(args[2], on);
            return;
        }
        app(Files.createTempDirectory("learned").toFile());
        Map<String, String> none = values(null, null, null);
        Map<String, String> all = values(CAP, ROAD, CURVE);

        // ---- the text
        String text = LearnedBackup.text("NEEV", all);
        check("the text is only the model and the values: " + text, text.matches("# egmp-aa-ev-learned v1\nmodel=NEEV\n"
                + "capacity_wh=72431 1\nroad_scale=18\\.42 19\ncharge_curve=[0-9. ;]+\ncrc32=[0-9a-f]{8}\n"));
        check("reads back", LearnedBackup.parse(text, "NEEV").equals(all));
        check("wrong model", "it is from another model".equals(refused(text, "CVEV")));
        check("a model that only starts the same", refused(text, "NEEV23") != null
                && refused(LearnedBackup.text("NEEV23", all), "NEEV") != null);
        check("a digit changed", "the file is damaged".equals(refused(text.replace("18.42", "18.43"), "NEEV")));
        boolean cut = true;
        for (int i = 0; i < text.length() - 1; i++) {
            cut &= refused(text.substring(0, i), "NEEV") != null;
        }
        check("cut off anywhere", cut);
        check("a later version", refused(text.replace("v1", "v2"), "NEEV").startsWith("not a backup"));
        StringBuilder big = new StringBuilder(text);
        while (big.length() <= LearnedBackup.MAX_BYTES) {
            big.append('\n');
        }
        check("too big", "the file is too big".equals(refused(big.toString(), "NEEV")));

        // ---- each value's own checks, with a good checksum
        String[][] bad = {
                {"capacity_wh", "29999 1"}, {"capacity_wh", "90001 1"}, {"capacity_wh", "72431"}, {"capacity_wh", "72431 2"},
                {"road_scale", "NaN 19"}, {"road_scale", "7.5 19"}, {"road_scale", "38.1 19"}, {"road_scale", "0 0"},
                {"road_scale", "-1 -1"}, {"road_scale", "900000 1000000"}, {"road_scale", "19"},
                {"charge_curve", "1.9 2"}, {"charge_curve", CURVE + ";1 1"},
                {"charge_curve", CURVE.replace("1.8 2", "3.3 2")}, {"charge_curve", CURVE.replace("1.8 2", "NaN 2")},
                {"charge_curve", CURVE.replace("0.95 1", "0.01 1")}, {"vin", "1"}, {"dc_curve", "0:1"}};
        for (String[] b : bad) {
            Map<String, String> m = values(null, null, null);
            m.put(b[0], b[1]);
            check("refused: " + b[0] + "=" + b[1],
                    "a value in it is out of range".equals(refused(LearnedBackup.text("NEEV", m), "NEEV")));
        }
        write("charge_curve", CURVE.replace("1.8 2", "NaN 2").replace(';', '\n') + "\n");
        restart(true);
        check("the learner doesn't load NaN either", ChargeLearn.sessions() == 0);

        // ---- a restore
        check("all three on a bare car", "restored capacity_wh road_scale charge_curve".equals(restore(text, none)));
        check("the learners' own files again", (CAP + "\n").equals(read("capacity_wh")) && (ROAD + "\n").equals(read("road_scale"))
                && (CURVE.replace(';', '\n') + "\n").equals(read("charge_curve")));
        check("and in memory, without a restart", RoadLearn.samples() == 19 && ChargeLearn.sessions() == 2
                && EvModelSender.capacityWh() == 72400);
        check("the backup for the drive has them", text.equals(read("learned_backup")));
        restart(true);
        check("and after a restart", RoadLearn.samples() == 19 && ChargeLearn.sessions() == 2
                && EvModelSender.capacityWh() == 72400);

        check("capacity learned first (seconds after a new install): the rest comes back",
                "restored road_scale charge_curve".equals(restore(text, values("63000 1", null, null))));
        check("... and the car's own capacity stays", "63000 1\n".equals(read("capacity_wh"))
                && EvModelSender.capacityWh() == 63000);
        check("one stretch of its own: kept", "restored capacity_wh charge_curve".equals(restore(text, values(null, "1.1 1", null)))
                && "1.1 1\n".equals(read("road_scale")) && RoadLearn.samples() == 1);
        String own = "1.0 1;0.0 0;0.0 0;1.0 1;0.0 0;0.0 0;0.0 0;0.0 0;0.0 0;0.0 0;0.0 0";
        check("values of its own for all: nothing changes", restore(text, values("63000 0", "1.1 1", own)).startsWith("not restored")
                && "63000 0\n".equals(read("capacity_wh")) && "1.1 1\n".equals(read("road_scale"))
                && (own.replace(';', '\n') + "\n").equals(read("charge_curve")));
        check("one bad value: none restored",
                restore(LearnedBackup.text("NEEV", values(CAP, "38.1 19", CURVE)), none).startsWith("not restored")
                && read("capacity_wh") == null && read("road_scale") == null && read("charge_curve") == null);
        check("another model's: none restored",
                restore(LearnedBackup.text("CVEV", all), none).startsWith("not restored: it is from another")
                && read("capacity_wh") == null && RoadLearn.samples() == 0);

        // ---- the learned capacity's own file: a slow drift is saved too
        wipe();
        write("capacity_wh", "70000 1\n");
        restart(true);
        float zero = 2f * EvModelTemplate.ENERGY_ZERO_PCT;
        for (int i = 0; i < 60; i++) {   // 800 Wh less: at most 80 Wh a sample, never 100
            EvModelSender.learnCapacityRow(180, Math.round(69200 * (180 - zero) / (200 - zero)));
        }
        int now = EvModelSender.capacityWh();
        int saved = Integer.parseInt(read("capacity_wh").trim().split(" ")[0]);
        check("a slow drift moves the estimate: " + now, now == 69200);
        check("... and the file follows it to within 100 Wh: " + saved, Math.abs(saved - now) <= 100);
        restart(true);
        check("... so the next start goes on from there: " + EvModelSender.capacityWh(), Math.abs(EvModelSender.capacityWh() - 69200) <= 100);
        long wrote = new File(dir, "capacity_wh").lastModified();
        new File(dir, "capacity_wh").setLastModified(wrote - 100000);
        wrote = new File(dir, "capacity_wh").lastModified();
        EvModelSender.learnCapacityRow(180, Math.round(69200 * (180 - zero) / (200 - zero)));
        check("nothing written while it stays put", wrote == new File(dir, "capacity_wh").lastModified());

        // ---- learning off
        wipe();
        restart(true);
        LearnedBackup.sync("NEEV", true);
        check("nothing learned yet: a backup without values (the service waits for it)",
                none.equals(LearnedBackup.parse(read("learned_backup"), "NEEV")));
        restart(false);
        check("turned off with nothing learned: nothing was forgotten", read("learned_forgotten") == null);
        write("learned_restore", text);
        LearnedBackup.sync("NEEV", false);
        check("learning off: not restored, no backup", read("learned_restore") == null && read("learned_backup") == null
                && read("road_scale") == null && read("learned_restored") == null);
        check("learners that are off take nothing", !RoadLearn.adopt(ROAD) && !ChargeLearn.adopt(CURVE.split(";")));
        restore(text, none);
        restart(false);
        check("turned off: forgotten on purpose", read("road_scale") == null && read("charge_curve") == null
                && read("learned_forgotten") != null);
        restart(true);
        write("learned_restore", text);
        LearnedBackup.sync("NEEV", true);
        check("... so on again restores nothing", read("learned_restored").startsWith("not restored: Learn this car")
                && read("road_scale") == null && RoadLearn.samples() == 0);

        wipe();
        dir.delete();
        System.out.println("LearnedBackupTest: " + passed + " ok, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
