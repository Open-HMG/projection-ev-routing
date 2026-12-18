#!/bin/sh
# The fixed library recipes on private stock copies of libautoreceiver_infobank.so (a folder,
# any names: EV_STOCK_LIBS). Skipped without it. For every library build in the folder:
#  - tools/evsites.py + tools/mkrecipe.py make its ev-sensor recipe again (the 48ee793a and
#    dbfe7bd2 builds are evsites.py's references, so they must be in the folder);
#  - HMG-API's MemRecipe (the SDK's) applies each ev-sensor-<md5> and route/aa-tbt-<md5>
#    recipe on its own library only: every other library refused, nothing written;
#  - on its own library the energy model's recipe and the Wireless mod's turn-by-turn one
#    both apply, one after the other, and so does the standalone build's merged recipe;
#  - NativeCheck finds the energy model's recipe in that library with its patches in
#    (sensor types up to 26), and none in the stock library.
# Needs HMGAPI_SDK and the classes from run.sh (CP). Prints md5s and ids only.
set -e
cd "$(dirname "$0")/../.."
if [ -z "${EV_STOCK_LIBS:-}" ]; then
    echo "skip  stock-test.sh (needs EV_STOCK_LIBS)"
    exit 0
fi
: "${HMGAPI_SDK:?set HMGAPI_SDK}" "${CP:?set CP (run.sh)}"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/lib"
for f in "$EV_STOCK_LIBS"/*; do
    [ -f "$f" ] || continue
    m=$(md5sum "$f" | cut -c1-8)
    [ -e "$T/lib/$m.so" ] || ln -s "$f" "$T/lib/$m.so"
done
for m in 48ee793a dbfe7bd2; do
    [ -e "$T/lib/$m.so" ] || { echo "FAIL  EV_STOCK_LIBS has no $m library (evsites.py's references)"; exit 1; }
done
fail=0
ok() { echo "ok    $1"; }
bad() { echo "FAIL  $1"; fail=1; }
R=hmgapi-mod/recipes
# 1. the recipes come out of the tools again (comments aside)
for f in $R/ev-sensor-*.recipe; do
    m=${f##*/ev-sensor-}; m=${m%.recipe}
    case $m in 48ee793a|route-*) continue ;; esac
    [ -e "$T/lib/$m.so" ] || { echo "skip  ev-sensor-$m: no library with that md5"; continue; }
    o=$(python3 -I hmgapi-mod/tools/evsites.py --us "$T/lib/48ee793a.so" --ceev "$T/lib/dbfe7bd2.so" "$T/lib/$m.so")
    avoid=""; [ -f hmgapi-mod/route/aa-tbt-$m.recipe ] && avoid="--avoid hmgapi-mod/route/aa-tbt-$m.recipe"
    # shellcheck disable=SC2086
    python3 -I hmgapi-mod/tools/mkrecipe.py "$T/lib/$m.so" "$T/ev-$m.recipe" --id ev-sensor-$m $o $avoid --max-type 26 >/dev/null
    if [ "$(grep -v '^#' "$T/ev-$m.recipe")" = "$(grep -v '^#' "$f")" ]; then ok "ev-sensor-$m: evsites.py and mkrecipe.py make it again"
    else bad "ev-sensor-$m: not what evsites.py and mkrecipe.py make from its library"; fi
done
# 2.-3. MemRecipe on every library; both mods' recipes together; the standalone build's merged ones
python3 -I hmgapi-mod/variants.py standalone "$T/solo" >/dev/null
cat > "$T/Stock.java" <<'J'
import hmgapi.engine.MemRecipe;
import java.io.File;
import java.nio.file.Files;
import java.util.*;

public class Stock {
    static final class Mem implements MemRecipe.Memory {
        final byte[] lib; final long base = 0x10000000L; final List<byte[]> code = new ArrayList<byte[]>();
        final List<Long> at = new ArrayList<Long>(); long next = 0x30000000L; int writes;
        Mem(byte[] b) { lib = b.clone(); }
        public byte[] peek(long a, int n) {
            for (int k = 0; k < at.size(); k++)
                if (a >= at.get(k) && a + n <= at.get(k) + code.get(k).length)
                    return Arrays.copyOfRange(code.get(k), (int) (a - at.get(k)), (int) (a - at.get(k)) + n);
            return Arrays.copyOfRange(lib, (int) (a - base), (int) (a - base) + n);
        }
        public boolean poke(long a, byte[] b) {
            writes++;
            for (int k = 0; k < at.size(); k++) if (a == at.get(k)) { code.set(k, b.clone()); return true; }
            System.arraycopy(b, 0, lib, (int) (a - base), b.length); return true;
        }
        public long mapCode(long hint, int n) {   // a fresh page run each time, within branch range
            long a = base + 0x1c4000L + at.size() * 0x10000L; at.add(a + (0x120)); code.add(new byte[0]); return a;
        }
    }
    static int word(byte[] b, int o) { return (b[o] & 255) | (b[o + 1] & 255) << 8 | (b[o + 2] & 255) << 16 | b[o + 3] << 24; }
    static long textEnd(byte[] b) {
        int phoff = word(b, 0x1c), phnum = (b[0x2c] & 255) | (b[0x2d] & 255) << 8; long end = 0;
        for (int k = 0; k < phnum; k++) { int p = phoff + 32 * k;
            if (word(b, p) == 1 && (word(b, p + 24) & 1) != 0) end = Math.max(end, (word(b, p + 8) & 0xffffffffL) + (word(b, p + 16) & 0xffffffffL)); }
        return end;
    }
    static MemRecipe read(File f) throws Exception { return MemRecipe.parse(new String(Files.readAllBytes(f.toPath()), "UTF-8")); }
    static String built(MemRecipe r) { return r.id.substring(r.id.lastIndexOf('-') + 1); }
    static int fail;
    static void check(boolean ok, String what) { System.out.println((ok ? "ok    " : "FAIL  ") + what); if (!ok) fail = 1; }
    // Stock <libs dir> <recipes...> -- <pairs: ev,tbt...> -- <merged...>
    public static void main(String[] a) throws Exception {
        File[] libs = new File(a[0]).listFiles();
        Arrays.sort(libs);
        int i = 1;
        List<File> single = new ArrayList<File>(), pairs = new ArrayList<File>(), merged = new ArrayList<File>();
        List<File> into = single;
        for (; i < a.length; i++) {
            if (a[i].equals("--")) { into = into == single ? pairs : merged; continue; }
            into.add(new File(a[i]));
        }
        Map<String, byte[]> byMd5 = new TreeMap<String, byte[]>();
        for (File l : libs) byMd5.put(l.getName().substring(0, 8), Files.readAllBytes(l.toPath()));
        for (File f : single) {
            MemRecipe r = read(f); int applied = 0, refused = 0; boolean good = true;
            for (Map.Entry<String, byte[]> e : byMd5.entrySet()) {
                Mem m = new Mem(e.getValue());
                MemRecipe.Result res = r.apply(m, m.base, textEnd(e.getValue()), MemRecipe.md5(e.getValue()));
                if (e.getKey().equals(built(r))) { good &= res.status == MemRecipe.Result.APPLIED; applied++; }
                else { good &= res.status == MemRecipe.Result.MISMATCH && m.writes == 0 && Arrays.equals(m.lib, e.getValue()); refused++; }
            }
            check(good && applied == 1, r.id + ": applies on its library only (refused, nothing written, on the other " + refused + ")");
        }
        for (int k = 0; k + 1 < pairs.size(); k += 2) {
            MemRecipe ev = read(pairs.get(k)), tbt = read(pairs.get(k + 1));
            byte[] lib = byMd5.get(built(ev));
            if (lib == null) continue;
            Mem m = new Mem(lib); long end = textEnd(lib);
            int s1 = tbt.apply(m, m.base, end, null).status, s2 = ev.apply(m, m.base, end, null).status;
            check(s1 == MemRecipe.Result.APPLIED && s2 == MemRecipe.Result.APPLIED, tbt.id + " then " + ev.id + ": both apply on one library (both mods)");
        }
        for (File f : merged) {
            MemRecipe r = read(f); byte[] lib = byMd5.get(built(r));
            if (lib == null) continue;
            Mem m = new Mem(lib);
            check(r.apply(m, m.base, textEnd(lib), null).status == MemRecipe.Result.APPLIED, r.id + " (standalone build): applies on its library");
        }
        System.exit(fail);
    }
}
J
javac -nowarn -cp "$HMGAPI_SDK/lib/hmgapi-engine.jar" -d "$T" "$T/Stock.java"
set --
for f in $R/ev-sensor-*.recipe; do set -- "$@" "$f"; done
for f in hmgapi-mod/route/aa-tbt-*.recipe; do set -- "$@" "$f"; done
set -- "$@" --
for f in $R/ev-sensor-*.recipe; do
    m=${f##*/ev-sensor-}; m=${m%.recipe}
    [ -f hmgapi-mod/route/aa-tbt-$m.recipe ] && set -- "$@" "$f" hmgapi-mod/route/aa-tbt-$m.recipe
done
set -- "$@" --
for f in "$T"/solo/recipes/*.recipe; do [ -f "$f" ] && set -- "$@" "$f"; done
java -cp "$T:$HMGAPI_SDK/lib/hmgapi-engine.jar" Stock "$T/lib" "$@" || fail=1
# 4. NativeCheck on each library with its energy model patches in, and on the stock library
for f in $R/ev-sensor-*.recipe; do
    m=${f##*/ev-sensor-}; m=${m%.recipe}
    [ -e "$T/lib/$m.so" ] || continue
    python3 -I - "$T/lib/$m.so" "$f" "$T/$m.patched" <<'PY'
import sys
b = bytearray(open(sys.argv[1], "rb").read())
for l in open(sys.argv[2]):
    w = l.split()
    if w and w[0] == "patch":
        p = bytes.fromhex(w[2]); o = int(w[1], 0); b[o:o + len(p)] = p
open(sys.argv[3], "wb").write(b)
PY
    nacs=no-nacs; grep -q 'EvConnectorType_IsValid' "$f" && nacs=nacs
    java -cp "$CP" com.google.android.projection.protocol.NativeCheckTest $R "$T/$m.patched" ev-sensor-$m 26 $nacs || fail=1
    java -cp "$CP" com.google.android.projection.protocol.NativeCheckTest $R "$T/lib/$m.so" none || fail=1
done
exit $fail
