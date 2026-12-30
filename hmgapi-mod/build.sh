#!/bin/sh
# Build the mod's two builds (hmgapi-mod/variants.py) into build/mod/:
#   egmp-aa-ev/             the Android Auto half and the CarPlay half (carplay/); CarPlay Identity
#                           and the Wireless CarPlay + Android Auto mod are optional requirements
#   egmp-aa-ev-standalone/  no requirements at all (Android Auto only)
# and, with a key, their signed packages dist/<id>-<version>.zip.
#
#   sh hmgapi-mod/build.sh                 the mod folders (unsigned)
#   sh hmgapi-mod/build.sh <author key>    plus the signed packages, through the SDK's mkmodpkg.sh
#
# Built with the HMG-API mod SDK that hmgapi-sdk.json pins (HMGAPI_SDK; hmgapi-mod/sdk.sh
# fetches it), a JDK and the Android SDK (build-tools, a platform android.jar; ANDROID_HOME),
# the Wireless mod's source folder (WIRELESS, for its CarPlay identification API; default
# ../hmgapi-wireless-cp-aa/wireless-carplay-aa) and clang with ld.lld (CLANG, LLD) for the
# CarPlay half's JNI bridge.
# A new author key:
#   java -cp "$HMGAPI_SDK/lib/hmgapi-engine.jar" hmgapi.engine.Signing keygen <key file>
#
# hooks.jar: the mod's code in GPM. The classes the NEMESIS build shares
# (gpm-ev/src: NavProto, PrecondCore, EvRowAgg, EvLogger, EvModelTemplate, RoadLearn, ChargeLearn, ChargeCurve, CanDb,
# EvDriveLog, EvUsbFeed) come from there unchanged, except EvDriveLog's package line in
# the log header; EvCar, EvModelSender and Precond are this mod's own
# (hmgapi-mod/src), with HmgApiEntry, HmgCar, NativeCheck and Relay, and what it shares
# with the relay service (hmgapi-mod/shared). Both builds carry these.
# The CarPlay half (carplay/src/java, org.egmp.carplay.ev) is in the full build's hooks.jar
# too, where HmgApiEntry hands it com.tcc.iap2server; the standalone build never runs it, so
# its hooks.jar leaves those classes (and their GPL-3.0-or-later) out. Its JNI bridge (files/libcarplayev.so),
# vehicle profiles (profiles/) and patches.json, which puts them on the unit by model
# (mod.json parts), go in the full build only, as carplay/tools/build-release.py builds them.
# relay.jar: the relay service (both builds), which decides on the preconditioning, with
# hmgapi-client.jar's classes, hmgapi-mod/shared and gpm-ev's PrecondCore and NavProto inside.
set -e
cd "$(dirname "$0")/.."
REPO=$PWD
[ -n "$HMGAPI_SDK" ] || eval "$(sh hmgapi-mod/sdk.sh)"
[ -f "$HMGAPI_SDK/lib/hmgapi-runtime.jar" ] || { echo "no HMG-API mod SDK at $HMGAPI_SDK (HMGAPI_SDK)" >&2; exit 1; }
HMGAPI_SDK=$(cd "$HMGAPI_SDK" && pwd)
. "$HMGAPI_SDK/bin/env.sh"
RT=$HMGAPI_SDK/lib/hmgapi-runtime.jar:$HMGAPI_SDK/lib/hmgapi-runtime-stubs.jar
CLIENT=$HMGAPI_SDK/lib/hmgapi-client.jar
WIRELESS=${WIRELESS:-$REPO/../hmgapi-wireless-cp-aa/wireless-carplay-aa}
WAPI=$WIRELESS/src/hmgapi/mods/wireless/api
[ -f "$WAPI/CarPlayIdentification.java" ] || { echo "no Wireless mod source with the CarPlay identification API at $WIRELESS (WIRELESS; 2.2.0-rc.4 or newer)" >&2; exit 1; }
CLANG=${CLANG:-clang}
LLD=${LLD:-ld.lld}
echo "== HMG-API mod SDK $(cat "$HMGAPI_SDK/VERSION")"
[ -x "$D8" ] && [ -f "$ANDROID_JAR" ] || { echo "Android SDK not found (ANDROID_HOME)" >&2; exit 1; }

ID=egmp-aa-ev
VER=$(sed -n 's/.*"version": *"\([^"]*\)".*/\1/p' hmgapi-mod/mod.json | head -1)
B=build/hmgapi
MOD=build/mod/$ID
SOLO=build/mod/$ID-standalone
PKG=com/google/android/projection/protocol
rm -rf "$B" "$MOD" "$SOLO"
mkdir -p "$B/src/$PKG" "$B/hooks" "$B/relay" "$MOD" "$SOLO"

echo "== hooks.jar"
for c in NavProto PrecondCore EvRowAgg EvLogger EvModelTemplate EvDriveLog EvUsbFeed RoadLearn ChargeLearn ChargeCurve CanDb; do
    cp "gpm-ev/src/$PKG/$c.java" "$B/src/$PKG/"
done
# the log header names the writer
sed -i.orig 's/static final String PKG = "aa.ev.model [^"]*";/static final String PKG = "egmp-aa-ev '"$VER"' (HMG-API)";/' "$B/src/$PKG/EvDriveLog.java"
grep -q "egmp-aa-ev $VER (HMG-API)" "$B/src/$PKG/EvDriveLog.java" || { echo "EvDriveLog PKG line not found" >&2; exit 1; }
rm -f "$B/src/$PKG/EvDriveLog.java.orig"
cp hmgapi-mod/src/$PKG/*.java hmgapi-mod/shared/src/$PKG/*.java "$B/src/$PKG/"
# the CarPlay half: compiled against the Wireless mod's API and the iAP2 service's classes
# (carplay/stubs), neither of which goes in the jar
CP_PKG=org/egmp/carplay/ev
mkdir -p "$B/compile-only"
javac --release 8 -Xlint:-options -nowarn -cp "$ANDROID_JAR" -d "$B/compile-only" \
    $(find "$WAPI" -name '*.java') $(find carplay/stubs -name '*.java')
javac --release 8 -Xlint:-options -nowarn -cp "$ANDROID_JAR:$RT:$B/compile-only" -d "$B/hooks" \
    $(find "$B/src" -name '*.java') $(find carplay/src/java -name '*.java') \
    gpm-ev/stubs/com/hkmc/cluster/NavigationCluster.java gpm-ev/stubs/com/hkmc/cluster/NavigationClusterListener.java
# our classes only: never the car's (stubs), HMG-API's or the Wireless mod's
hooks_jar() {   # hooks_jar <jar> <package>...
    J=$1; shift
    "$D8" --release --min-api 19 --lib "$ANDROID_JAR" --classpath "$HMGAPI_SDK/lib/hmgapi-runtime.jar" \
        --classpath "$HMGAPI_SDK/lib/hmgapi-runtime-stubs.jar" --classpath "$B/compile-only" \
        --classpath "$B/hooks" --output "$J" $(for p in "$@"; do find "$B/hooks/$p" -name '*.class'; done)
}
hooks_jar "$MOD/hooks.jar" "$PKG" "$CP_PKG"
hooks_jar "$SOLO/hooks.jar" "$PKG"   # Android Auto only (HmgApiEntry finds the CarPlay half by name)
for c in $(cd "$B/hooks" && find "$PKG" "$CP_PKG" -name '*.class' | sed 's/\.class$//' | sort); do
    unzip -p "$MOD/hooks.jar" classes.dex | grep -q "L$c;" || { echo "class not in hooks.jar: $c" >&2; exit 1; }
done

echo "== relay.jar"
mkdir -p "$B/relay-classes"
(cd "$B/relay-classes" && jar xf "$CLIENT" hmgapi)
javac --release 8 -Xlint:-options -nowarn -cp "$ANDROID_JAR:$CLIENT" -d "$B/relay-classes" \
    $(find hmgapi-mod/service/src hmgapi-mod/shared/src -name '*.java') "gpm-ev/src/$PKG/PrecondCore.java" "gpm-ev/src/$PKG/NavProto.java"
"$D8" --release --min-api 19 --lib "$ANDROID_JAR" --output "$MOD/relay.jar" $(find "$B/relay-classes" -name '*.class')

echo "== libcarplayev.so"
# the CarPlay half's JNI bridge, with carplay/tools/build-release.py's flags
JH=${JAVA_HOME:-$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.home = //p')}
JNI_MD=$(find "$JH/include" -name jni_md.h | head -1)
[ -f "$JH/include/jni.h" ] && [ -n "$JNI_MD" ] || { echo "no JNI headers under $JH/include (JAVA_HOME)" >&2; exit 1; }
N=$B/native
mkdir -p "$N"
ARM="--target=armv7a-linux-androideabi -mthumb -march=armv7-a -mfloat-abi=soft -Os -ffreestanding -fno-builtin -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables"
echo 'void *dlopen(const char *p,int f){return 0;} void *dlsym(void *h,const char *s){return 0;}' > "$N/dl.c"
"$CLANG" $ARM -fPIC -c "$N/dl.c" -o "$N/dl.o"
"$LLD" -shared -soname libdl.so -o "$N/libdl.so" "$N/dl.o"
"$CLANG" $ARM -fPIC -fvisibility=hidden -Icarplay/src/native/compat -I"$JH/include" -I"$(dirname "$JNI_MD")" \
    -Wall -Wextra -Werror -c carplay/src/native/bridge_jni.c -o "$N/bridge_jni.o"
"$LLD" -shared --no-undefined --hash-style=sysv -z now -soname libcarplayev.so --build-id=none \
    -o "$N/libcarplayev.so" "$N/bridge_jni.o" "$N/libdl.so"

echo "== mod folders"
python3 hmgapi-mod/variants.py full "$MOD" >/dev/null
python3 hmgapi-mod/variants.py standalone "$SOLO" >/dev/null
for d in "$MOD" "$SOLO"; do
    mkdir -p "$d/recipes" "$d/scripts"
    cp hmgapi-mod/recipes/*.recipe hmgapi-mod/recipes/*.sites "$d/recipes/"
    cp hmgapi-mod/scripts/offload.sh "$d/scripts/"
    chmod 755 "$d/scripts/offload.sh"
done
cp "$MOD/relay.jar" "$SOLO/"
# the CarPlay half's files, full build only: the bridge, one profile per model (carplay/release.json),
# patches.json that puts them on the unit, and the CarPlay half's licence and notice
mkdir -p "$MOD/files" "$MOD/profiles"
cp "$N/libcarplayev.so" "$MOD/files/"
python3 - "$MOD/profiles" <<'PY'
import json, shutil, sys
for p in json.load(open("carplay/release.json"))["profiles"]:
    shutil.copyfile("carplay/vehicles/" + p["path"], "%s/%s.json" % (sys.argv[1], p["model"].lower()))
PY
cp hmgapi-mod/patches.json "$MOD/"
# the CarPlay mod's author agreeing to the take-over ("replaces" egmp-carplay-ev-routing, signed
# with that mod's key: Signing handover), full build only; kept in every release once it exists
[ ! -f hmgapi-mod/key-handover.json ] || cp hmgapi-mod/key-handover.json "$MOD/"
cp LICENSE "$MOD/LICENSE"
cp LICENSE "$SOLO/LICENSE"
cp carplay/LICENSE "$MOD/LICENSE-carplay"
cp carplay/NOTICE.md "$MOD/NOTICE-carplay.md"
# the offload service asks HMG-API for its USB folder by the mod's id
sed -i.orig "s/^MOD=$ID\$/MOD=$ID-standalone/" "$SOLO/scripts/offload.sh" && rm -f "$SOLO/scripts/offload.sh.orig"
grep -q "^MOD=$ID-standalone\$" "$SOLO/scripts/offload.sh" || { echo "offload.sh: MOD line not found" >&2; exit 1; }
for d in "$MOD" "$SOLO"; do
    if grep -l "$(printf '\r')" "$d/scripts/offload.sh" "$d"/*.json >/dev/null 2>&1; then
        echo "CRLF line endings in $d (the head unit's shell can't run them)" >&2
        exit 1
    fi
    echo "-- $d"
    (cd "$d" && find . -type f | sort | xargs md5sum 2>/dev/null || (cd "$d" && find . -type f | sort | xargs md5 -r))
done

if [ -n "$1" ]; then
    echo "== signed packages"
    mkdir -p dist
    for d in "$MOD" "$SOLO"; do
        # the SDK's packer signs with <key> and the <key>.pub beside it, then verifies
        OUT=$REPO/$B/pkg sh "$HMGAPI_SDK/bin/mkmodpkg.sh" "$REPO/$d" "$1" > "$B/mkmodpkg.log" 2>&1 || { cat "$B/mkmodpkg.log" >&2; exit 1; }
        Z=$(tail -1 "$B/mkmodpkg.log")
        [ -f "$Z" ] || { cat "$B/mkmodpkg.log" >&2; echo "no signed package made" >&2; exit 1; }
        cp "$Z" dist/
        echo "dist/$(basename "$Z")"
    done
fi
