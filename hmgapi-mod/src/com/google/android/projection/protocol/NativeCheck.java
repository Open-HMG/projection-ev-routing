package com.google.android.projection.protocol;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * Is one of egmp's Android Auto library recipes really in place in this process?
 *
 * HMG-API applies the first of the mod's recipes (mod.json hooks.native) that fits
 * the library build when GPM loads it, and writes nothing if none does or if one
 * overlaps another mod's; it doesn't tell the mod which, if any. So before
 * offering sensor 23 or sending through reportDiagnosticsData, this reads each
 * recipe's patch lines back from the process's own memory (/proc/self/mem at the
 * library's code mapping) and accepts a recipe whose every patch is there.
 * Unpatched, the library would drop sensor 23 and send our bytes as a
 * diagnostics report: both stay off then.
 *
 * The sites come from the recipe files themselves (read in the zygote, where
 * the mod's folder is readable; see HmgApiEntry.zygoteInit), so supporting
 * another library build is one more recipe in recipes/ and mod.json, with no
 * change here.
 *
 * The relocatable recipe (recipes/*.sites, mod.json hooks.native_sites) has no
 * offsets of its own: HMG-API (after 1.1.0-rc.2) finds them for this unit's
 * library and keeps the plain recipe it made in /data/hmgapi/public/sites/<mod>/
 * (hmgapi.engine.SiteRecipes), readable by apps. When no fixed recipe is in place,
 * that result for this library's md5 is read back the same way. An HMG-API without
 * native_sites never writes one, so nothing changes there. BUILT_IN is the US Ioniq 5 260507 recipe's, for a mod loaded
 * live (without a zygote start). Normal installed mods load both the Ioniq 5
 * and Ioniq 6 recipes from their folder in zygoteInit.
 */
final class NativeCheck {
    private NativeCheck() {}

    static final String LIB = "libautoreceiver_infobank.so";

    /** one recipe's patch lines: file offsets and the bytes written there */
    static final class Recipe {
        final String id;
        final List<Long> offsets = new ArrayList<Long>();
        final List<String> bytes = new ArrayList<String>();

        Recipe(String id) {
            this.id = id;
        }

        Recipe(String id, Recipe from) {
            this.id = id;
            offsets.addAll(from.offsets);
            bytes.addAll(from.bytes);
        }
    }

    /** recipes/ev-sensor-48ee793a.recipe's patch lines (types up to 26: the energy model and the battery % curve) */
    static final Recipe BUILT_IN = new Recipe("ev-sensor-48ee793a (built in)");

    static {
        BUILT_IN.offsets.add(0x144ec2L);
        BUILT_IN.bytes.add("1928");
        BUILT_IN.offsets.add(0xbb29eL);
        BUILT_IN.bytes.add("4ff00007");
        BUILT_IN.offsets.add(0xbb638L);
        BUILT_IN.bytes.add("f6f79bb9");
    }

    private static final List<Recipe> sRecipes = new ArrayList<Recipe>();
    /** relocatable recipes: {name in the mod ("recipes/x.sites"), md5 of its text} */
    private static final List<String[]> sSites = new ArrayList<String[]>();
    private static String sMod = "egmp-aa-ev";
    /** where HMG-API keeps resolved relocatable recipes (hmgapi.engine.SiteRecipes.DIR) */
    static File sSitesDir = new File("/data/hmgapi/public/sites");
    static File sLibFile = new File("/system/lib/" + LIB);
    private static volatile String sLibMd5;
    /** the relocatable recipes resolved for this library, once found */
    private static final List<Recipe> sResolved = new ArrayList<Recipe>();
    private static volatile String sOk;   // the recipe found in place
    private static volatile String sWhy = "not checked";

    static void load(File dir) {
        load(dir, null);
    }

    /**
     * Reads every recipes/*.recipe of the mod, and notes its recipes/*.sites (in the zygote:
     * its folder is readable there). mod: the mod's id, the folder HMG-API keeps its
     * resolved relocatable recipes in.
     */
    static synchronized void load(File dir, String mod) {
        if (mod != null) {
            sMod = mod;
        }
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) {
            return;
        }
        java.util.Arrays.sort(files);
        for (File f : files) {
            if (f.getName().endsWith(".sites")) {
                // as for the fixed ones below: only relocatable recipes with the energy model's
                // patches (ev-sensor.sites, ev-sensor-route*.sites); the route data alone
                // (route*.sites) resolving must not turn the energy model on
                if (!f.getName().startsWith("ev-sensor")) {
                    continue;
                }
                try {
                    sSites.add(new String[] {dir.getName() + "/" + f.getName(), md5(readBytes(f))});
                } catch (Exception e) {
                    android.util.Log.w("EvModelSender", "recipe " + f.getName() + " not read: " + e);
                }
                continue;
            }
            if (!f.getName().endsWith(".recipe")) {
                continue;
            }
            try {
                Recipe r = parse(read(f));
                // only recipes with the energy model's patches (ev-sensor-*, and the standalone
                // build's ev-sensor-route-*); a route-only one (route-*) must not turn it on
                if (!r.offsets.isEmpty() && r.id.startsWith("ev-sensor")) {
                    sRecipes.add(r);
                }
            } catch (Exception e) {
                android.util.Log.w("EvModelSender", "recipe " + f.getName() + " not read: " + e);
            }
        }
    }

    /** A recipe's id and patch lines (hmgapi.engine.MemRecipe's format); other lines are ignored. */
    static Recipe parse(String text) {
        Recipe r = new Recipe("?");
        String id = null;
        for (String line : text.split("\n")) {
            int hash = line.indexOf('#');
            String l = (hash >= 0 ? line.substring(0, hash) : line).trim();
            if (l.length() == 0) {
                continue;
            }
            String[] w = l.split("\\s+");
            if ("id".equals(w[0]) && w.length > 1) {
                id = w[1];
            } else if ("patch".equals(w[0]) && w.length > 2) {
                r.offsets.add(Long.decode(w[1]));
                r.bytes.add(w[2].toLowerCase());
            }
        }
        if (id == null) {
            return r;
        }
        Recipe named = new Recipe(id);
        named.offsets.addAll(r.offsets);
        named.bytes.addAll(r.bytes);
        return named;
    }

    static List<Recipe> recipes() {
        synchronized (NativeCheck.class) {
            List<Recipe> all = sRecipes.isEmpty() ? new ArrayList<Recipe>(java.util.Collections.singletonList(BUILT_IN))
                    : new ArrayList<Recipe>(sRecipes);
            all.addAll(sResolved);
            return all;
        }
    }

    /**
     * A file name in HMG-API's sites folder, as HMG-API 2.0 writes it (hmgapi.engine.SiteRecipes.safe):
     * letters, digits, '.' and '-' as they are, every other byte of the UTF-8 name ('/' and '_' too)
     * as _xx, so recipes/ev-sensor.sites is recipes_2fev-sensor.sites. Keep the two in step.
     */
    static String safe(String name) {
        byte[] bs;
        try {
            bs = name.getBytes("UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        StringBuilder b = new StringBuilder();
        for (byte c : bs) {
            char ch = (char) (c & 0xff);
            if (ch < 0x80 && (Character.isLetterOrDigit(ch) || ch == '.' || ch == '-')) b.append(ch);
            else b.append('_').append(String.format("%02x", c & 0xff));
        }
        return b.toString();
    }

    /**
     * The relocatable recipes HMG-API resolved for this library (libMd5), as plain ones;
     * why gets each one it hasn't (yet).
     */
    static List<Recipe> resolvedSites(String libMd5, StringBuilder why) {
        List<Recipe> out = new ArrayList<Recipe>();
        List<String[]> sites;
        String mod;
        synchronized (NativeCheck.class) {
            sites = new ArrayList<String[]>(sSites);
            mod = sMod;
        }
        for (String[] s : sites) {
            File base = new File(new File(sSitesDir, safe(mod)), safe(s[0]) + "." + s[1].substring(0, 8) + "." + libMd5);
            File ok = new File(base.getPath() + ".recipe"), no = new File(base.getPath() + ".why");
            String miss;
            try {
                if (ok.isFile()) {
                    Recipe r = parse(read(ok));
                    if (!r.offsets.isEmpty() && r.id.startsWith("ev-sensor")) {
                        out.add(new Recipe(r.id + " (found for " + libMd5.substring(0, 8) + ")", r));
                        continue;
                    }
                    miss = s[0] + ": empty result";
                } else if (no.isFile()) {
                    miss = s[0] + ": " + read(no).trim();
                } else {
                    miss = s[0] + ": not resolved for this library (md5 " + libMd5
                            + ") yet; HMG-API with native_sites does it at its next start";
                }
            } catch (Exception e) {
                miss = s[0] + ": " + e;
            }
            if (why.length() > 0) {
                why.append("; ");
            }
            why.append(miss);
        }
        return out;
    }

    /** the library's memory, from its file offset 0 */
    interface Memory {
        byte[] read(long offset, int len) throws Exception;
    }

    /**
     * The first recipe whose every patch is in memory, or null; why says what
     * didn't match otherwise.
     */
    static String find(List<Recipe> recipes, Memory mem, StringBuilder why) throws Exception {
        for (Recipe r : recipes) {
            String miss = null;
            for (int i = 0; i < r.offsets.size() && miss == null; i++) {
                String want = r.bytes.get(i);
                String got = hex(mem.read(r.offsets.get(i), want.length() / 2));
                if (!got.equals(want)) {
                    miss = String.format("%s: 0x%x is %s, not %s", r.id, r.offsets.get(i), got, want);
                }
            }
            if (miss == null) {
                return r.id;
            }
            if (why.length() > 0) {
                why.append("; ");
            }
            why.append(miss);
        }
        return null;
    }

    /**
     * The highest sensor type the library in memory accepts, from the recipe in place:
     * its SensorType_IsValid patch is cmp r0,#n (2 bytes, "nn28"), types 1..n+1. 0 if no
     * recipe is in place; 23 for a recipe without that patch.
     */
    static int maxSensorType() {
        if (!patched()) {
            return 0;
        }
        for (Recipe r : recipes()) {
            if (r.id.equals(sOk)) {
                return maxSensorType(r);
            }
        }
        return 23;
    }

    static int maxSensorType(Recipe r) {
        for (String b : r.bytes) {
            // SensorType_IsValid's cmp r0,#imm: #0x14 stock (types 1..21) to #0x19 (1..26)
            if (b.length() == 4 && b.endsWith("28")) {
                int imm = Integer.parseInt(b.substring(0, 2), 16);
                if (imm >= 0x14 && imm <= 0x19) return imm + 1;
            }
        }
        return 23;
    }

    /** NACS (connector type 14) gets through the library: the recipe in memory widens EvConnectorType_IsValid. */
    static boolean nacs() {
        if (!patched()) {
            return false;
        }
        for (Recipe r : recipes()) {
            if (r.id.equals(sOk)) {
                return nacs(r);
            }
        }
        return false;
    }

    /** EvConnectorType_IsValid's cmp r0,#9 -> cmp r0,#14 is one of the recipe's patches */
    static boolean nacs(Recipe r) {
        for (String b : r.bytes) {
            if (b.equals("0e28")) return true;
        }
        return false;
    }

    static boolean patched() {
        if (sOk != null) {
            return true;
        }
        try {
            final long base = codeBase();
            if (base == 0) {
                sWhy = LIB + " isn't loaded";
                return false;
            }
            final RandomAccessFile mem = new RandomAccessFile("/proc/self/mem", "r");
            try {
                StringBuilder why = new StringBuilder();
                Memory m = new Memory() {
                    @Override
                    public byte[] read(long offset, int len) throws Exception {
                        byte[] b = new byte[len];
                        mem.seek(base + offset);
                        mem.readFully(b);
                        return b;
                    }
                };
                String ok = find(recipes(), m, why);
                if (ok == null && sResolved.isEmpty() && !sSites.isEmpty()) {
                    // no fixed recipe in place: the relocatable one, as HMG-API resolved it here
                    if (sLibMd5 == null) {
                        sLibMd5 = md5(readBytes(sLibFile));
                    }
                    List<Recipe> found = resolvedSites(sLibMd5, why);
                    synchronized (NativeCheck.class) {
                        sResolved.addAll(found);
                    }
                    ok = find(found, m, why);
                }
                if (ok == null) {
                    sWhy = why.toString();
                    return false;
                }
                sOk = ok;
                sWhy = ok + " in place";
                return true;
            } finally {
                mem.close();
            }
        } catch (Throwable t) {
            sWhy = "can't read it back: " + t;
            return false;
        }
    }

    static String why() {
        return sWhy;
    }

    /** where the library's file offset 0 is mapped (its code segment), 0 if not loaded */
    static long codeBase() throws Exception {
        BufferedReader in = new BufferedReader(new FileReader("/proc/self/maps"));
        try {
            String l;
            while ((l = in.readLine()) != null) {
                String[] w = l.trim().split("\\s+");
                if (w.length < 6 || !w[5].endsWith("/" + LIB) || w[1].indexOf('x') < 0
                        || Long.parseLong(w[2], 16) != 0) {
                    continue;
                }
                return Long.parseLong(w[0].substring(0, w[0].indexOf('-')), 16);
            }
            return 0;
        } finally {
            in.close();
        }
    }

    static String read(File f) throws Exception {
        StringBuilder s = new StringBuilder();
        BufferedReader in = new BufferedReader(new FileReader(f));
        try {
            String l;
            while ((l = in.readLine()) != null) {
                s.append(l).append('\n');
            }
        } finally {
            in.close();
        }
        return s.toString();
    }

    static byte[] readBytes(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    static String md5(byte[] b) throws Exception {
        return hex(java.security.MessageDigest.getInstance("MD5").digest(b));
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) {
            s.append(String.format("%02x", x & 0xff));
        }
        return s.toString();
    }
}
