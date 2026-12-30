#!/bin/sh
# Host tests for the HMG-API mod (desktop JVM, no car):
#  - egmp's own tests (gpm-ev/test: PrecondTest, SenderRowTest, EvLogTest,
#    ScaleTest) against the mod's classes: the shared logic, and the EV log row
#    and model scaling with the mod's EvCar / EvModelSender in place
#  - PrecondConfigTest: the preconditioning thresholds from the mod's settings
#  - PrecondRouteTest: the navigation hooks through Precond to the relay: the route is read
#    with preconditioning off (or on another EV), and nothing is started
#  - SocCurveTest: the battery % curve message (sensor 26), as Maps reads it
#  - ModTest: Precond's HMG-API vehicle (start / route / stop to the relay),
#    sensor 23, EvCar without a hook map
#  - RelayTest: the relay service's requests to HMG-API, and the state it keeps
#  - SharedStateTest: what GPM copies to the relay (learned values, the journal)
#  - LearnedBackupTest: the learned values' backup text, its checks, and what a restore
#    may change; learned-test.sh: the same through the offload script, drive and all
#  - ContractTest: Apple's charging contract from the 4.1 curve Google gets (the CarPlay
#    half's ModelContracts) against the CarPlay half's hand-made profiles, and its consumption
#    values from what the Android Auto half learned
#  - PlugsTest: the ev_connectors setting's plugs in the CarPlay identification API's numbers
#  - SitesCheckTest: NativeCheck with the relocatable recipe HMG-API resolved
#  - recipe-test.sh: tools/mkrecipe.py and NativeCheck on synthetic libraries
#  - sites-test.sh: recipes/ev-sensor.sites by HMG-API's SiteFind on a stock library
#    (SITEFIND_CP, EV_STOCK_LIBRARY; skipped without them)
#  - check-scripts.sh, offload-test.sh: the offload service script
#  - engine-test.sh: both built mods through HMG-API's own engine (needs
#    sh hmgapi-mod/build.sh first)
#   [WIRELESS=<the Wireless mod's folder>] sh hmgapi-mod/test/run.sh
# with the HMG-API mod SDK and hook maps hmgapi-mod/sdk.sh fetches (or HMGAPI_SDK, HMGAPI_MAPS)
set -e
cd "$(dirname "$0")/../.."
REPO=$PWD
[ -n "$HMGAPI_SDK" ] && [ -n "$HMGAPI_MAPS" ] || eval "$(sh hmgapi-mod/sdk.sh)"
HMGAPI_SDK=$(cd "$HMGAPI_SDK" && pwd)
. "$HMGAPI_SDK/bin/env.sh"
RT=$HMGAPI_SDK/lib/hmgapi-runtime.jar:$HMGAPI_SDK/lib/hmgapi-runtime-stubs.jar
CLIENT=$HMGAPI_SDK/lib/hmgapi-client.jar
PKG=com/google/android/projection/protocol
OUT=build/hmgapi-test
rm -rf "$OUT" && mkdir -p "$OUT/classes"

# the shim's Log/SystemClock/Binder/Parcel/Handler first, then the mod's classes over the shared ones
javac -nowarn -d "$OUT/classes" -cp "$ANDROID_JAR:$RT:$CLIENT" \
    gpm-ev/test/shim/android/util/Log.java gpm-ev/test/shim/android/os/SystemClock.java \
    hmgapi-mod/test/shim/android/os/Binder.java hmgapi-mod/test/shim/android/os/Parcel.java \
    hmgapi-mod/test/shim/android/os/Handler.java hmgapi-mod/test/shim/android/os/HandlerThread.java hmgapi-mod/test/shim/android/os/Looper.java hmgapi-mod/test/shim/android/os/SystemProperties.java \
    gpm-ev/src/$PKG/NavProto.java gpm-ev/src/$PKG/PrecondCore.java gpm-ev/src/$PKG/EvRowAgg.java \
    gpm-ev/src/$PKG/EvLogger.java gpm-ev/src/$PKG/EvModelTemplate.java gpm-ev/src/$PKG/EvDriveLog.java gpm-ev/src/$PKG/EvUsbFeed.java gpm-ev/src/$PKG/RoadLearn.java \
    gpm-ev/src/$PKG/ChargeLearn.java gpm-ev/src/$PKG/ChargeCurve.java gpm-ev/src/$PKG/ChargerAhead.java gpm-ev/src/$PKG/CanDb.java gpm-ev/test/ChargerAheadTest.java \
    hmgapi-mod/src/$PKG/*.java \
    gpm-ev/stubs/com/hkmc/cluster/NavigationCluster.java gpm-ev/stubs/com/hkmc/cluster/NavigationClusterListener.java \
    gpm-ev/test/PrecondTest.java gpm-ev/test/SenderRowTest.java gpm-ev/test/EvLogTest.java gpm-ev/test/ScaleTest.java gpm-ev/test/RoadLearnTest.java gpm-ev/test/ChargeLearnTest.java \
    hmgapi-mod/test/ModTest.java hmgapi-mod/test/CanDbTest.java hmgapi-mod/test/SocCurveTest.java hmgapi-mod/test/WinterTest.java hmgapi-mod/test/NativeCheckTest.java hmgapi-mod/test/SitesCheckTest.java hmgapi-mod/test/PrecondConfigTest.java hmgapi-mod/test/PrecondRouteTest.java hmgapi-mod/test/SharedStateTest.java \
    hmgapi-mod/test/LearnedBackupTest.java hmgapi-mod/test/shim/android/app/ActivityThread.java \
    hmgapi-mod/service/src/dev/egmp/aaev/RelayService.java hmgapi-mod/test/RelayTest.java \
    carplay/src/java/org/egmp/carplay/ev/app/ModelContracts.java carplay/src/java/org/egmp/carplay/ev/app/RelayState.java hmgapi-mod/test/ContractTest.java \
    carplay/src/java/org/egmp/carplay/ev/Plugs.java hmgapi-mod/test/PlugsTest.java
CP="$REPO/$OUT/classes:$RT:$CLIENT:$ANDROID_JAR"
# from gpm-ev/, where egmp's tests find ../tools/evlog_schema.json
for t in PrecondTest PrecondConfigTest PrecondRouteTest SenderRowTest EvLogTest ScaleTest RoadLearnTest ChargeLearnTest ModTest CanDbTest SocCurveTest WinterTest SharedStateTest LearnedBackupTest ChargerAheadTest; do
    rc=0
    (cd gpm-ev && java -cp "$CP" com.google.android.projection.protocol.$t) > "$OUT/$t.log" 2>&1 || rc=$?
    grep -v "not found by name; using" "$OUT/$t.log" || true
    [ $rc -eq 0 ] || { echo "FAIL  $t"; exit 1; }
done
java -cp "$CP" dev.egmp.aaev.RelayTest
javac -nowarn -cp "$CP" -d "$OUT/accepted" hmgapi-mod/test/accepted/*.java
java -cp "$OUT/accepted:$CP" dev.egmp.aaev.AcceptedSocketTest
java -cp "$CP" com.google.android.projection.protocol.ContractTest
java -cp "$CP" org.egmp.carplay.ev.PlugsTest
java -cp "$CP" com.google.android.projection.protocol.SitesCheckTest hmgapi-mod/recipes/ev-sensor.sites
CP="$CP" sh hmgapi-mod/test/recipe-test.sh
sh hmgapi-mod/test/sites-test.sh

HMGAPI_SDK="$HMGAPI_SDK" sh hmgapi-mod/test/check-scripts.sh
sh hmgapi-mod/test/offload-test.sh
CP="$CP" sh hmgapi-mod/test/learned-test.sh
HMGAPI_SDK="$HMGAPI_SDK" HMGAPI_MAPS="$HMGAPI_MAPS" sh hmgapi-mod/test/engine-test.sh
