package com.google.android.projection.protocol;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GPM's half of the USB backup of what the mod has learned about the car (docs/LOGGING.md).
 * The root "offload" service (scripts/offload.sh) carries files between GPM's files dir and
 * the drive and never touches a learner's file; everything that needs the learners' checks,
 * their locks or their file ownership happens here, on SharedState's thread, once a minute:
 *
 *   BACKUP     written here: the backup as it goes on the drive. There whenever learning is
 *              on, even with nothing learned yet: to the service that means "ready".
 *   RESTORE    put here by the service: a drive's backup with a value this car lacks. Checked
 *              whole, then each value goes to its learner's adopt(), which takes it only
 *              while it has learned nothing itself, under its own lock, and saves its own
 *              file. So a value learned meanwhile wins, and GPM owns the files as before.
 *   RESULT     the answer, "restored <keys>" or "not restored: <why>" (the service shows
 *              the pop-up). Written before RESTORE is deleted, which ends the exchange.
 *   FORGOTTEN  "Learn this car" was turned off while something was learned: the owner
 *              deleted it on purpose, so no backup is restored on this car any more, even
 *              after it's turned on again. Goes only with the app's data.
 *
 * The text: MAGIC, "model=<code>", a "<key>=<value>" line per learned value (SharedState's
 * one-line form of the learner's file), "crc32=<8 hex digits>" of everything before it. No
 * VIN, serial number, date or place.
 */
final class LearnedBackup {
    private static final String TAG = "EvModelSender";
    static final String BACKUP = "learned_backup";
    static final String RESTORE = "learned_restore";
    static final String RESULT = "learned_restored";
    static final String FORGOTTEN = "learned_forgotten";
    static final String MAGIC = "# egmp-aa-ev-learned v1";
    static final int MAX_BYTES = 4096;   // offload.sh: LEARNED_MAX
    static final String[] KEYS = {EvModelSender.CAP_FILE, RoadLearn.FILE, ChargeLearn.FILE};

    private static volatile boolean sLearning = true;

    private LearnedBackup() {}

    /** Why a backup isn't restored. */
    static final class Refused extends Exception {
        Refused(String why) {
            super(why);
        }
    }

    /** "Learn this car" as GPM starts; call before the learners' setEnabled(), which deletes. */
    static void setLearning(boolean on) {
        sLearning = on;
        try {
            if (!on && (isFile(RoadLearn.FILE) || isFile(ChargeLearn.FILE))) {
                write(FORGOTTEN, "learning turned off\n");
            }
        } catch (Throwable t) {
            Log.w(TAG, "learned backup: " + t);
        }
    }

    /** One round. Never throws. */
    static void sync() {
        sync(EvLogger.productShort(EvDriveLog.prop("ro.build.product")),
                sLearning && HmgApiEntry.on("model_learning"));
    }

    static void sync(String model, boolean learning) {
        try {
            File in = EvModelSender.appFile(RESTORE);
            if (in == null) {
                return;
            }
            if (!learning || "unknown".equals(model)) {
                delete(BACKUP);
                delete(RESTORE);
                return;
            }
            String result = null;
            if (in.isFile()) {
                try {
                    result = "restored" + restore(in, model);
                } catch (Refused e) {
                    result = "not restored: " + e.getMessage();
                }
                Log.i(TAG, "learned values from a USB backup: " + result);
            }
            String now = text(model, learned());
            if (!now.equals(read(BACKUP))) {
                write(BACKUP, now);
            }
            if (result != null) {
                write(RESULT, result + "\n");
                delete(RESTORE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "learned backup: " + t);
        }
    }

    /** What's learned, by key, from the learners' files (each written whole). */
    static Map<String, String> learned() {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (String k : KEYS) {
            String v = SharedState.fileValue(k);
            if (valid(k, v)) {
                m.put(k, v);
            }
        }
        return m;
    }

    /** A value its learner would load, with something learned in it. */
    static boolean valid(String key, String v) {
        if (!SharedState.shareable(v)) {
            return false;
        }
        if (RoadLearn.FILE.equals(key)) {
            double[] r = RoadLearn.parse(v);
            return r != null && r[1] > 0;
        }
        if (ChargeLearn.FILE.equals(key)) {
            double[][] c = ChargeLearn.parse(v.split(";"));
            return c != null && c[0][1] > 0;
        }
        return EvModelSender.CAP_FILE.equals(key) && EvModelSender.capacityOk(v);
    }

    static String text(String model, Map<String, String> values) {
        StringBuilder s = new StringBuilder(MAGIC).append("\nmodel=").append(model).append('\n');
        for (Map.Entry<String, String> e : values.entrySet()) {
            s.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return s + "crc32=" + crc(s.toString()) + "\n";
    }

    private static String crc(String s) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        for (int i = 0; i < s.length(); i++) {
            c.update(s.charAt(i));   // parse() is given ISO-8859-1: one byte a char
        }
        String h = Long.toHexString(c.getValue());
        return "00000000".substring(h.length()) + h;
    }

    /** A backup's values, all of them checked; any doubt refuses the whole file. */
    static Map<String, String> parse(String text, String model) throws Refused {
        if (text.length() > MAX_BYTES) {
            throw new Refused("the file is too big");
        }
        if (!text.startsWith(MAGIC + "\n")) {
            throw new Refused("not a backup this version can read");
        }
        int at = text.lastIndexOf("crc32=");
        if (at < 0 || !text.substring(at).trim().equals("crc32=" + crc(text.substring(0, at)))) {
            throw new Refused("the file is damaged");
        }
        String[] lines = text.substring(0, at).split("\n");
        if (lines.length < 2 || !lines[1].equals("model=" + model)) {
            throw new Refused("it is from another model");
        }
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 2; i < lines.length; i++) {
            int eq = lines[i].indexOf('=');
            String k = eq < 0 ? "" : lines[i].substring(0, eq);
            String v = lines[i].substring(eq + 1);
            if (!valid(k, v) || m.put(k, v) != null) {
                throw new Refused("a value in it is out of range");
            }
        }
        return m;
    }

    /** Hands the learners what they lack; the keys taken (" a b"). */
    private static String restore(File in, String model) throws Exception {
        if (isFile(FORGOTTEN)) {
            throw new Refused("Learn this car was turned off, which deleted the learned values");
        }
        if (in.length() > MAX_BYTES) {
            throw new Refused("the file is too big");
        }
        Map<String, String> m = parse(read(RESTORE), model);
        StringBuilder done = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            boolean taken = RoadLearn.FILE.equals(k) ? RoadLearn.adopt(v)
                    : ChargeLearn.FILE.equals(k) ? ChargeLearn.adopt(v.split(";"))
                    : EvModelSender.adoptCapacity(v);
            if (taken) {
                done.append(' ').append(k);
            }
        }
        if (done.length() == 0) {
            throw new Refused("the car has its own values");
        }
        return done.toString();
    }

    // ---- files in GPM's files dir --------------------------------------------------

    private static boolean isFile(String name) {
        File f = EvModelSender.appFile(name);
        return f != null && f.isFile();
    }

    /** At most MAX_BYTES + 1 bytes of it, or null when it isn't there. */
    private static String read(String name) throws java.io.IOException {
        if (!isFile(name)) {
            return null;
        }
        FileInputStream in = new FileInputStream(EvModelSender.appFile(name));
        try {
            byte[] b = new byte[MAX_BYTES + 1];
            int n = 0;
            int r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) {
                n += r;
            }
            return new String(b, 0, n, "ISO-8859-1");
        } finally {
            in.close();
        }
    }

    private static void write(String name, String text) throws java.io.IOException {
        File f = EvModelSender.appFile(name);
        if (f == null) {
            return;
        }
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(text.getBytes("ISO-8859-1"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new java.io.IOException("can't write " + name);
        }
    }

    private static void delete(String name) {
        File f = EvModelSender.appFile(name);
        if (f != null && f.exists() && !f.delete()) {
            Log.w(TAG, "can't delete " + f);
        }
    }
}
