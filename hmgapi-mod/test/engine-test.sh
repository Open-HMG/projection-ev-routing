#!/bin/sh
# The built mod (build/mod/egmp-aa-ev, from hmgapi-mod/build.sh) through HMG-API's
# own engine on a desktop JVM, on fake US Ioniq 5 units (260507 and 260903) and
# every other E-GMP unit (EV6, Canadian cars, Ioniq 6) whose map the HMG-API checkout has. The
# test uses HMG-API's real hook maps: the mod.json is valid, every hook point it
# declares is mapped and planned, its services, command, USB folder and Android
# Auto settings are taken, and each library recipe parses and stays clear of
# the Wireless mod's recipe for the same library build.
# Both builds (hmgapi-mod/variants.py): egmp-aa-ev, beside the Wireless mod it requires, and
# egmp-aa-ev-standalone, alone (no Wireless, no CarPlay half). Then the two together:
# HMG-API refuses that (their "conflicts").
#   HMGAPI_SDK=<unpacked mod SDK> HMGAPI_MAPS=<HMG-API's maps/> WIRELESS=<the Wireless mod's folder> \
#     sh hmgapi-mod/test/engine-test.sh
# (hmgapi-mod/sdk.sh sets the first two; WIRELESS defaults to ../hmgapi-wireless-cp-aa/wireless-carplay-aa)
set -e
cd "$(dirname "$0")/../.."
REPO=$PWD
[ -f "${HMGAPI_SDK:-/nonexistent}/lib/hmgapi-engine.jar" ] || { echo "no mod SDK (HMGAPI_SDK; eval \"\$(sh hmgapi-mod/sdk.sh)\")"; exit 1; }
[ -d "${HMGAPI_MAPS:-/nonexistent}" ] || { echo "no hook maps (HMGAPI_MAPS: HMG-API's maps/ at the SDK's commit; hmgapi-mod/sdk.sh)"; exit 1; }
WIRELESS=${WIRELESS:-$REPO/../hmgapi-wireless-cp-aa/wireless-carplay-aa}
[ -f "$WIRELESS/mod.json" ] || { echo "no Wireless mod at $WIRELESS (set WIRELESS to its folder in Open-HMG/hmgapi-wireless-cp-aa)"; exit 1; }
WIRELESS=$(cd "$WIRELESS" && pwd)
FULL=$REPO/build/mod/egmp-aa-ev
SOLO=$REPO/build/mod/egmp-aa-ev-standalone
[ -f "$FULL/hooks.jar" ] && [ -f "$SOLO/hooks.jar" ] || { echo "build the mods first: sh hmgapi-mod/build.sh"; exit 1; }
CP=$HMGAPI_SDK/lib/hmgapi-engine.jar
# The full build needs HMG-API 2.0 (its optional requirements: HMG-API before 2.0 reads them
# as plain ones, and its two CarPlay identity providers conflict). With an SDK whose engine
# is older, its plans are refused, so only that refusal and what needs no plan are checked.
ENGINE_V=$(javap -cp "$CP" -constants hmgapi.engine.Engine | sed -n 's/.*HMGAPI_VERSION = "\(.*\)";/\1/p')
case "$ENGINE_V" in [01].*) OLD20=1 ;; *) OLD20=0 ;; esac
T=$(mktemp -d); D=$(mktemp -d)
trap 'rm -rf "$T" "$D"' EXIT
fail=0
has() { case "$3" in *"$2"*) echo "ok    $1" ;; *) echo "FAIL  $1: wanted [$2] in:"; echo "$3" | sed 's/^/        /'; fail=1 ;; esac; }
hasnt() { case "$3" in *"$2"*) echo "FAIL  $1: [$2] in:"; echo "$3" | sed 's/^/        /'; fail=1 ;; *) echo "ok    $1" ;; esac; }
notfor() { case "$2" in *"not listed for"*|*"needs model"*) echo "ok    $1" ;; *) echo "FAIL  $1: neither \"not listed for\" nor \"needs model\" in: $2"; fail=1 ;; esac; }   # the listed setups, or the model list

unit() {   # unit <ro.build.product> <mod folder>...: a fake head unit with the maps and those mods
    R=$T/$1; rm -rf "$R"; P1=$1; shift
    mkdir -p "$R/system/lib" "$R/system/app" "$R/data/hmgapi/mods" "$R/data/hmgapi/settings"
    mkdir -p "$R/sys/bus/sdio/devices/mmc1:0001:1"   # the Wi-Fi chip, seen (every EV here has one): the Wireless mod's hmgapi.wifi
    mkdir -p "$R/system/onebin/test_us" && echo "/system/etc/permissions/com.hkmc.software.wifi.module.xml" > "$R/system/onebin/test_us/featurexml.cfg"   # its {onebin} (HMGAPI_ONEBIN)
    printf 'ro.build.product=%s\nro.build.version.release=4.4.2\n' "$P1" > "$R/system/build.prop"
    cp -r "$HMGAPI_MAPS" "$R/data/hmgapi/maps"
    cp "$HMGAPI_SDK/points.txt" "$R/data/hmgapi/maps/points.txt"
    [ -f "$HMGAPI_SDK/point-allow.txt" ] && cp "$HMGAPI_SDK/point-allow.txt" "$R/data/hmgapi/maps/point-allow.txt"   # 2.0: per-point limits
    for m in "$@"; do
        cp -r "$m" "$R/data/hmgapi/mods/$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$m/mod.json")"
    done
    # Testing maps lets this off-car fixture exercise maps that are not marked
    # verified yet (the CEEV 260903 map itself is car-verified).
    mkdir -p "$R/data/hmgapi/settings/allow" && touch "$R/data/hmgapi/settings/allow/testing_maps"
    # Each map is tied to the md5s of the stock files it was made from. The fake
    # unit gets a stand-in for each, and its copy of the maps those stand-ins'
    # md5s, so the engine runs with the real point names (no car files here).
    python3 - "$R" <<'PY'
import glob, hashlib, json, os, sys
R = sys.argv[1]
for cj in glob.glob(R + "/data/hmgapi/maps/*/*/*/*/car.json"):
    car = json.load(open(cj))
    for key in ("files", "app_files"):
        files = car.get(key)
        if not isinstance(files, dict):
            continue
        for path in files:
            f = R + path
            os.makedirs(os.path.dirname(f), exist_ok=True)
            if not os.path.exists(f):
                open(f, "wb").write(("stand-in " + path).encode())
            files[path] = hashlib.md5(open(f, "rb").read()).hexdigest()
    json.dump(car, open(cj, "w"), indent=2)
PY
}
eng() { set +e; out=$(HMGAPI_ROOT=$R HMGAPI_HOST=1 HMGAPI_PRODUCT=$P1 HMGAPI_ONEBIN=test_us java -cp "$CP" hmgapi.engine.Engine "$@" 2>&1); rc=$?; set -e; }

PRODUCTS="NEEV23.USA.0000.V015.012.260507 NEEV23SE.USA.0000.V015.012.260507 NEEV.USA.0000.V015.012.260507 NEEV23.USA.0000.V016.010.260903"
# and every other E-GMP car whose map the SDK's HMG-API has
for e in "kia/ev6/usa/260507 CVEV.USA.0000.V015.012.260507" "kia/ev6/can/260206 CVEV.CAN.0000.V015.010.260206" \
         "hyundai/neev/can/260206 NEEV.CAN.0000.V015.010.260206" "hyundai/ceev/usa/260903 CEEV.USA.0000.V016.010.260903"; do
    set -- $e
    [ -f "$HMGAPI_MAPS/$1/car.json" ] && PRODUCTS="$PRODUCTS $2"
done
# an EV that isn't E-GMP (Niro EV): the standalone build runs on it; the full one only where
# the Wireless mod it requires does, which is the Wireless mod's to say
OTHER=""
[ -f "$HMGAPI_MAPS/kia/sg2ev/usa/260507/car.json" ] && OTHER="SG2EV.USA.0000.V015.012.260507"

cat > "$D/R.java" <<'J'
import hmgapi.engine.MemRecipe;
import java.nio.file.*;
public class R {
    public static void main(String[] a) throws Exception {
        MemRecipe ours = MemRecipe.parse(new String(Files.readAllBytes(Paths.get(a[0]))));
        System.out.println("recipe " + ours.id + ": " + ours.verifies.size() + " verify, " + ours.patchAt.size() + " patch");
        for (int i = 1; i < a.length; i++) {
            MemRecipe o = MemRecipe.parse(new String(Files.readAllBytes(Paths.get(a[i]))));
            for (long[] x : ours.regions()) for (long[] y : o.regions())
                if (x[0] < y[1] && y[0] < x[1]) { System.out.println("OVERLAP with " + o.id + " at 0x" + Long.toHexString(x[0])); System.exit(1); }
            System.out.println("clear of " + o.id);
        }
    }
}
J
cat > "$D/C.java" <<'J'
import hmgapi.engine.MemRecipe;
import java.nio.file.*;
import java.util.*;
/** C <combined> <part>...: the combined recipe's regions are its parts' (that exist), none twice */
public class C {
    public static void main(String[] a) throws Exception {
        MemRecipe all = MemRecipe.parse(new String(Files.readAllBytes(Paths.get(a[0]))));
        List<String> want = new ArrayList<String>(), got = new ArrayList<String>();
        for (long[] x : all.regions()) got.add(x[0] + "-" + x[1]);
        for (int i = 1; i < a.length; i++) {
            if (!Files.exists(Paths.get(a[i]))) continue;
            for (long[] x : MemRecipe.parse(new String(Files.readAllBytes(Paths.get(a[i])))).regions()) want.add(x[0] + "-" + x[1]);
        }
        long[][] r = all.regions().toArray(new long[0][]);
        for (int i = 0; i < r.length; i++) for (int j = i + 1; j < r.length; j++)
            if (r[i][0] < r[j][1] && r[j][0] < r[i][1]) { System.out.println("OVERLAP inside " + all.id + " at 0x" + Long.toHexString(r[i][0])); System.exit(1); }
        Collections.sort(want); Collections.sort(got);
        System.out.println(want.equals(got) ? all.id + ": same regions (" + got.size() + ")" : all.id + ": regions differ " + got + " vs " + want);
        System.exit(want.equals(got) ? 0 : 1);
    }
}
J
javac -cp "$CP" -d "$D" "$D/R.java" "$D/C.java"

# check_mod <mod folder> <full|standalone>
check_mod() {
    MOD=$1; KIND=$2
    ID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$MOD/mod.json")
    echo "=== $ID"
    if [ $KIND = full ] && [ $OLD20 = 1 ]; then
        P=NEEV23.USA.0000.V015.012.260507
        unit $P "$MOD" "$WIRELESS"
        eng plan
        has "$P: below HMG-API 2.0 (this SDK's engine is $ENGINE_V) the full build is refused" "needs HMG-API >=2.0.0-0" "$out"
        echo "skip  $ID's plan checks: they need HMG-API 2.0's engine (HMGAPI_SDK with one)"
    else
    if [ $KIND = full ]; then
        for P in $OTHER; do
            unit $P "$MOD" "$WIRELESS"
            eng plan
            hasnt "$P: no mod.json errors, matches the car" "$ID: " "$(echo "$out" | grep -i 'error\|isn.t one\|must be\|needs \|matches none' | grep -v ': part [a-z0-9]* left out: ' || true)"
            r=$(echo "$out" | grep "$ID won't load" || true)
            case "$r" in
                "") echo "ok    $P: hooks load (the Wireless mod runs here)" ;;
                *"requires wireless-carplay-aa, which isn't loaded"*) echo "ok    $P: waits only for the Wireless mod, which doesn't run here (the standalone build does)" ;;
                *) echo "FAIL  $P: won't load for its own reason: $r"; fail=1 ;;
            esac
        done
        PLAN=$PRODUCTS
    else
        PLAN="$PRODUCTS $OTHER"
    fi
    for P in $PLAN; do
        if [ $KIND = full ]; then unit $P "$MOD" "$WIRELESS"; else unit $P "$MOD"; fi
        eng plan
        has "$P: plan runs" "$ID" "$out"
        hasnt "$P: no mod.json errors, matches the car" "$ID: " "$(echo "$out" | grep -i 'error\|isn.t one\|must be\|needs \|matches none' | grep -v ': part [a-z0-9]* left out: ' || true)"
        # (the conditioning command's own description says when a start is refused)
        hasnt "$P: hooks not refused" "refused" "$(echo "$out" | grep -v '^vehicle ' || true)"
        hasnt "$P: hooks load" "won't load" "$out"
        has "$P: offload service" "offload" "$out"
        if [ $KIND = full ]; then
            # Wireless 3.0 hooks it no more (turn-by-turn moved to projection-tbt): shared only with an older one
            if grep -q '"gpm.navigation_status.next_turn"' "$WIRELESS/mod.json"; then
                has "$P: shares GPM's next-turn callback with the Wireless mod" "androidauto.NavigationStatus.nextTurn: " "$out"
            else
                hasnt "$P: the next-turn callback its own (Wireless 3.0 doesn't hook it)" "androidauto.NavigationStatus.nextTurn: " "$out"
            fi
        else
            hasnt "$P: no Wireless mod needed" "wireless-carplay-aa" "$out"
        fi
        # both builds precondition: the standalone one with its own route data patch
        has "$P: conditioning command" "conditioning" "$out"
        has "$P: relay service" "relay" "$out"
        has "$P: the relay service's readings taken (RelayVehicle)" "reads hv.ready, hv.conditioning, hv.conditioning_active [$ID]" "$out"
        if [ $KIND = full ]; then
            # the CarPlay half's files (mod.json parts, patches.json): its four models only, each with its profile
            case $P in
                NEEV23.*|NEEV23SE.*|NEEV.*) want=hyundai/ioniq-5 ;;
                CVEV.*) want=kia/ev6 ;;
                CEEV.*) want=hyundai/ioniq-6 ;;
                *) want= ;;
            esac
            if [ -n "$want" ]; then
                has "$P: the CarPlay half's bridge" "/system/lib/libcarplayev.so [$ID]" "$out"
                has "$P: its ${want#*/} profile" "/system/etc/carplay.ev-routing/profile.json [$ID] -> $(md5of carplay/vehicles/$want/profiles.json)" "$out"
            else
                hasnt "$P: no CarPlay files on another model" "libcarplayev" "$out"
            fi
        else
            hasnt "$P: no CarPlay half in the standalone build" "libcarplayev" "$out"
        fi
        echo "$out" > "$T/plan-$ID-$P.txt"
    done
    if [ $KIND = full ]; then
        P=NEEV23.USA.0000.V015.012.260507
        unit $P "$MOD" "$WIRELESS"
        echo '{"carplay_ev": false}' > "$R/data/hmgapi/settings/$ID.json"
        eng plan
        hasnt "$P: CarPlay EV routing off: no bridge" "libcarplayev" "$out"
        hasnt "$P: ... and no profile" "carplay.ev-routing" "$out"
        has "$P: ... the Android Auto half as before" "service  $ID/relay" "$out"
        has "takes over from the CarPlay mod and the standalone build (HMG-API's catalogue, #543)" "['egmp-carplay-ev-routing <1.0.0', 'egmp-aa-ev-standalone <1.0.0']" \
            "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("replaces"))' "$MOD/mod.json")"
        has "... and never runs beside it" "egmp-carplay-ev-routing" \
            "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["conflicts"])' "$MOD/mod.json")"
        has "the CarPlay mod's capacity setting carried over: same key, a text default" "auto" \
            "$(python3 -c 'import json,sys; print([s["default"] for s in json.load(open(sys.argv[1]))["settings"] if s["key"] == "battery_capacity_wh_override"])' "$MOD/settings.json")"
        # nobody has seen an iPhone name a charger to these cars: off until docs/CAR-TEST-0.9.md passes
        has "preconditioning for Apple Maps: off by default, or watch only, or on" "off ['off', 'watch', 'on']" \
            "$(setting precond_carplay "$MOD")"
        # not checked against Apple Maps' own arrival energy yet: the owner turns it on
        has "Apple Maps with the learned consumption: off by default" "False" "$(setting carplay_learned_consumption "$MOD")"
    else
        for k in carplay_ev precond_carplay carplay_learned_consumption battery_capacity_wh_override; do
            has "standalone: no CarPlay setting $k" "none" "$(setting $k "$MOD")"
        done
        # before 1.1.0 every reading of the car came back as an error (HMG-API #145): no preconditioning
        has "standalone: HMG-API 1.1.0 or newer" ">=1.1.0" \
            "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["hmgapi"])' "$MOD/mod.json")"
        hasnt "standalone: its settings don't speak of Apple Maps or an iPhone" "yes" \
            "$(grep -q 'Apple Maps\|iPhone\|CarPlay EV' "$MOD/settings.json" && echo yes || echo no)"
        hasnt "standalone: replaces nothing, no CarPlay settings" "carplay" \
            "$(python3 -c 'import json,sys; m=json.load(open(sys.argv[1])); print(m.get("replaces"), m.get("parts"), [s["key"] for s in json.load(open(sys.argv[2]))["settings"]])' "$MOD/mod.json" "$MOD/settings.json")"
    fi
    fi
    # which cars the mod is for (mod.json "system"), by HMG-API's own check: every EV
    # model HMG-API can map (E-GMP, and Kona Electric, Niro EV, Soul EV, Ioniq Electric),
    # any region and firmware. Whether it
    # runs is then up to HMG-API's map for that unit (hooks off without one), the library
    # recipe for its Android Auto library build (no energy model without one), and the
    # mod's own EV check (EvCar.notAnEvWeFit). Any other model, gas cars included, isn't
    for P in NEEV23.USA.0000.V017.001.261201 NEEV23SE.USA.0000.V015.012.260507 CEEV.USA.0000.V016.010.260903 \
             CEEV.USA.0000.V017.001.261201 NEEV23.USA.0000.V014.005.250101 CVEV.USA.0000.V015.012.260507 \
             CVEV.CAN.0000.V015.010.260206 NEEV.CAN.0000.V015.010.260206 OSEV.USA.0000.V015.012.260507 \
             SG2EV.USA.0000.V015.012.260507 DE22EV.CAN.0000.V015.010.260206 SK3EV22.USA.0000.V015.012.260507; do
        has "$P: for this car" "ok: $ID supports this unit" "$(sys $P)"
    done
    notfor "a Kia K5 (gas): not for this car" "$(sys DL3.USA.0000.V015.012.260507)"
    notfor "a K5 Hybrid: not for this car" "$(sys DL3HEV.USA.0000.V015.012.260507)"
    notfor "a Niro Hybrid: not for this car" "$(sys SG2HEV.USA.0000.V015.012.260507)"
    notfor "a Niro Plug-in Hybrid: not for this car" "$(sys SG2PHEV.USA.0000.V015.012.260507)"
    if [ $KIND = standalone ] || [ $OLD20 = 0 ]; then
        P=NEEV23.USA.0000.V017.001.261201
        if [ $KIND = full ]; then unit $P "$MOD" "$WIRELESS"; else unit $P "$MOD"; fi
        eng plan
        has "$P: no map yet, so its hooks are off" "$ID won't load" "$out"
    fi

    # every hook point the mod declares is in each car's map (the "all hooks are there" check)
    for m in $(for c in "$HMGAPI_MAPS"/*/*/*/*/car.json; do dirname "$c"; done); do
    r=$(python3 - "$MOD/mod.json" "$m" "$HMGAPI_SDK/aliases.json" <<'PY'
import glob, json, os, sys
mod = json.load(open(sys.argv[1]))
# HMG-API 2.0 renamed its points (old id -> new id in the SDK's aliases.json) and maps them
# by the new ids; the engine takes a mod's old ids through the same table
aliases = json.load(open(sys.argv[3])) if os.path.exists(sys.argv[3]) else {}
have = {}
for f in glob.glob(sys.argv[2] + "/*.json"):
    if not f.endswith("/car.json"):
        have.update(json.load(open(f)))
missing = json.load(open(sys.argv[2] + "/car.json")).get("missing", {})
want = list(mod["hooks"]["points"]) + [
    # read or called by name through Points (HmgCar, HmgApiEntry)
    "framework.car_services.hev", "framework.car_services.bcm", "framework.car_services.datc",
    "framework.hscan_adapter.service_name", "framework.hev_service_stub.as_interface",
    "framework.hscan_service_stub.as_interface", "framework.datc_service_stub.as_interface",
    "framework.bcm_service_stub.as_interface", "framework.hev_service.hev_status", "framework.hev_flag",
    "framework.hev_flag.battery_conditioning", "framework.hev_flag.ev_ready",
    "framework.hscan_service.car_speed", "framework.hscan_service.hv_health",
    "framework.bcm_service.register_listener", "framework.bcm_listener", "framework.bcm_listener_stub",
    "framework.bcm_listener_stub.as_interface", "framework.runtime.load_library", "framework.runtime.load"]
gone = [p for p in want if aliases.get(p, p) not in have or aliases.get(p, p) in missing]
print("missing: " + " ".join(gone) if gone else "all %d mapped" % len(want))
PY
)
        has "${m#$HMGAPI_MAPS/}: every point the mod uses is mapped" "all " "$r"
    done

    # the recipes: parse, and no region overlaps the Wireless mod's recipe for that library build
    for ours in "$MOD"/recipes/ev-sensor-*.recipe; do
        case "$ours" in */ev-sensor-route-*) continue ;; esac
        suffix=${ours##*/ev-sensor-}; suffix=${suffix%.recipe}
        wireless="$WIRELESS/recipes/aa-tbt-$suffix.recipe"
        set +e
        if [ -f "$wireless" ]; then r=$(java -cp "$CP:$D" R "$ours" "$wireless" 2>&1); rc=$?
        else r=$(java -cp "$CP:$D" R "$ours" 2>&1); rc=$?
        fi
        set -e
        # 4 verify / 3 patch, plus one of each where the recipe also widens the connector types (NACS)
        nv=$(grep -c '^verify' "$ours"); np=$(grep -c '^patch' "$ours")
        has "recipe ev-sensor-$suffix parses ($nv verify, $np patch)" "$nv verify, $np patch" "$r"
        [ -f "$wireless" ] && has "recipe ev-sensor-$suffix clear of the matching Wireless recipe" "clear of aa-tbt-$suffix" "$r"
        [ $rc -eq 0 ] || { echo "FAIL  recipe check: $r"; fail=1; }
    done
    # both builds': the energy model's and the Wireless mod's route data in one, each
    # as the Wireless mod has it (so its regions are the Wireless recipe's, and ours clear of them)
    for ours in "$MOD"/recipes/ev-sensor-route-*.recipe "$MOD"/recipes/route-*.recipe; do
        [ -f "$ours" ] || continue
        name=${ours##*/}; name=${name%.recipe}; md5=${name##*-}
        set +e; r=$(java -cp "$CP:$D" C "$ours" "hmgapi-mod/route/aa-tbt-$md5.recipe" "hmgapi-mod/recipes/ev-sensor-$md5.recipe" 2>&1); rc=$?; set -e
        has "recipe $name: the Wireless mod's route data recipe plus ours, no region twice" "same regions" "$r"
        [ $rc -eq 0 ] || { echo "FAIL  recipe check: $r"; fail=1; }
        has "$name listed in mod.json before the energy model's own" "recipes/$name.recipe" \
            "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["hooks"]["native"]["libautoreceiver_infobank.so"][0:3])' "$MOD/mod.json")"
    done
    # the relocatable ones (variants.py route_sites): ev-sensor.sites merged with each of
    # projection-tbt's route data recipes first, then ev-sensor.sites, then the route data alone
    has "relocatable recipes in order: energy model and route data, energy model, route data" "in order" \
        "$(python3 -I - "$MOD" <<'PY'
import json, os, sys
ns = json.load(open(sys.argv[1] + "/mod.json"))["hooks"]["native_sites"]["libautoreceiver_infobank.so"]
tbt = sorted((f for f in os.listdir("hmgapi-mod/route") if f.endswith(".sites")), key=lambda f: (f != "aa-tbt.sites", f))
want = (["recipes/ev-sensor-route%s.sites" % f[6:-6] for f in tbt] + ["recipes/ev-sensor.sites"]
        + ["recipes/route%s.sites" % f[6:-6] for f in tbt])
gone = [n for n in want if not os.path.isfile(os.path.join(sys.argv[1], n))]
print("in order" if ns == want and not gone else "got %s, missing %s" % (ns, gone))
PY
)"
    # the CarPlay mod's author's handover (key-handover.json, for "replaces"): the full build
    # carries it once it exists in hmgapi-mod/, the standalone build (no "replaces") never
    want=no; [ "$KIND" = full ] && [ -f hmgapi-mod/key-handover.json ] && want=yes
    has "key-handover.json in the $KIND build: $want" "$want" "$([ -f "$MOD/key-handover.json" ] && echo yes || echo no)"
}
# whose code each build carries, with its licence: the CarPlay half (GPL-3.0-or-later, another
# author's) in the full build only
code() { unzip -p "$1/hooks.jar" classes.dex | LC_ALL=C grep -q "Lorg/egmp/carplay/" && echo "CarPlay classes" || echo "Android Auto only"; }
echo "=== licences"
has "full build: the CarPlay half's classes" "CarPlay classes" "$(code "$FULL")"
has "... with its licence and notice" "LICENSE LICENSE-carplay NOTICE-carplay.md" "$(cd "$FULL" && echo LICENSE* NOTICE*)"
has "standalone build: none of them" "Android Auto only" "$(code "$SOLO")"
has "... and the licence of what it has" "LICENSE" "$(cd "$SOLO" && ls)"

setting() { python3 -c 'import json,sys; s=[x for x in json.load(open(sys.argv[2]+"/settings.json"))["settings"] if x["key"]==sys.argv[1]]; print(s[0]["default"], [o["value"] for o in s[0].get("options", [])]) if s else print("none")' "$1" "$2"; }   # setting <key> <mod folder>: its default and choices
md5of() { python3 -c 'import hashlib,sys; print(hashlib.md5(open(sys.argv[1],"rb").read()).hexdigest())' "$1"; }
sys() { HMGAPI_ROOT=$T/none HMGAPI_PRODUCT=$1 java -cp "$CP" hmgapi.engine.SystemCheck "$MOD" 2>&1 || true; }

check_mod "$FULL" full
check_mod "$SOLO" standalone

# the EVs from HMG-API 2.0's newer maps, matched by product and firmware as the maps list them
# (AwsomeFox on #60): each map's products accepted by the full build, a build of the same model
# with no map not. The standalone build (HMG-API 1.x too, where they have no map) keeps the
# models it had, so it takes none of them: on 2.0 they use the full build
echo "=== the EVs on the newer maps"
NEW="OSPEEV.USA.0000.V100.001.260903 OSPEEV23.CAN.0000.V100.001.260903 SK3EVPE.USA.0000.V100.001.260903
     OSPEEV.BRA.0000.V100.001.260415
     AX1EV.JPN.0000.V100.001.260729 AX1EV.KOR.0000.V100.001.260902 AX1EVKEV.KOR.0000.V100.001.260902
     HREV22.KOR.0000.V100.001.260902 PUEV26.KOR.0000.V100.001.260902 TAMEV.KOR.0000.V100.001.260902"
MOD=$SOLO
for P in $NEW; do
    hasnt "egmp-aa-ev-standalone: $P (a newer build: HMG-API 2.0's full build) refused" "supports this unit" "$(sys $P)"
done
# the Creta Electric is a model code (#50), as the others in the list: both builds take it
for P in SU2IEV.IND.0000.V102.001.260430 SU2IEV.IND.0000.V100.001.260902; do
    has "egmp-aa-ev-standalone: $P (SU2IEV, in the model list) accepted" "ok: egmp-aa-ev-standalone supports this unit" "$(sys $P)"
done
has "egmp-aa-ev-standalone: one system entry, the model list" "1 model" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["system"]; print(len(s), " ".join(s[0]))' "$SOLO/mod.json")"
for MOD in "$FULL" "$SOLO"; do
    id=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$MOD/mod.json")
    [ "$MOD" = "$FULL" ] && for P in $NEW SU2IEV.IND.0000.V102.001.260430 SU2IEV.IND.0000.V100.001.260902; do
        has "$id: $P accepted" "ok: $id supports this unit" "$(sys $P)"
    done
    for P in OSPEEV.USA.0000.V100.001.260507 SK3EVPE.CAN.0000.V100.001.260206 AX1EV.USA.0000.V100.001.260903 \
             TAMEV.KOR.0000.V100.001.260415; do
        hasnt "$id: $P (no map for it) refused" "supports this unit" "$(sys $P)"
    done
done

echo "=== both"
P=NEEV23.USA.0000.V015.012.260507
unit $P "$FULL" "$SOLO" "$WIRELESS"
eng plan
# HMG-API (1.1.0) checks "conflicts" only for mods that change files, so this plan
# doesn't refuse it yet: HmgApiEntry.standDown keeps the standalone build off instead
# (ModTest). Both declare the other, so it's refused here once HMG-API checks it.
has "both builds declare the other in conflicts" "egmp-aa-ev egmp-aa-ev-standalone" "$(python3 -c 'import json,sys; print(" ".join(sorted(c for f in sys.argv[1:] for c in json.load(open(f))["conflicts"])))' "$FULL/mod.json" "$SOLO/mod.json")"
unit $P "$SOLO" "$WIRELESS"
eng plan
# (the fake unit has no Wi-Fi chip, so the Wireless mod itself reports it doesn't fit: not a conflict)
hasnt "standalone beside the Wireless mod: no conflict" "conflict" "$out"

if [ $OLD20 = 0 ]; then
echo "=== Wireless 3.0"
# Wireless 3.0 moves its turn-by-turn library patch (Maps' route data) to projection-tbt: the
# full build carries that patch too (merged with the energy model's, as the standalone build),
# so it runs beside 3.0, and yields its route data to Phone Turn-by-Turn when that's on (ModTest)
W3=$D/wireless3/wireless-carplay-aa
mkdir -p "$D/wireless3" && cp -r "$WIRELESS" "$W3"
python3 - "$W3/mod.json" <<'PY2'
import json, sys
m = json.load(open(sys.argv[1])); m["version"] = "3.0.0-beta.1"
json.dump(m, open(sys.argv[1], "w"), indent=2)
PY2
unit $P "$FULL" "$W3"
eng plan
hasnt "full build beside Wireless 3.0.0-beta.1: loads" "egmp-aa-ev won't load" "$out"
has "... its route data recipes listed first" "ev-sensor-route" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["hooks"]["native"]["libautoreceiver_infobank.so"][0].split("/")[-1].rsplit("-",1)[0])' "$FULL/mod.json")"

echo "=== no Wireless mod (no Wi-Fi chip, wired only)"
# HMG-API 2.0 loads the full build without its optional requirements: Android Auto runs, and
# the CarPlay half stays off unless CarPlay Identity or Wireless 2.2 is on (ModTest)
unit $P "$FULL"
eng plan
hasnt "full build alone: loads" "egmp-aa-ev won't load" "$out"
has "... says it runs without them" "optional" "$out"
fi

if [ $OLD20 = 0 ]; then
echo "=== from the standalone build to the full one"
# HMG-API 2.0's catalogue planner (catalog-plan, updates) with a cached catalogue made from the
# built mod.json files, both signed with one throwaway key, as ours are with one key: the owner of
# the standalone build is offered the full one, which goes in and takes the old one out in one go
sig() { java -cp "$CP" hmgapi.engine.Signing "$@"; }
sig keygen "$D/a.key" > /dev/null; sig keygen "$D/o.key" > /dev/null
owner() {   # owner <catalogue mod folder> <installed mod folder>=<version>=<key>...: a unit with those installed
    C=$1; shift
    unit $P
    for x in "$@"; do
        d=${x%%=*}; v=${x#*=}; k=${v#*=}; v=${v%%=*}
        id=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$d/mod.json")
        cp -r "$d" "$R/data/hmgapi/mods/$id"
        python3 -c 'import json,sys; p=sys.argv[1]; m=json.load(open(p)); m["version"]=sys.argv[2]; json.dump(m,open(p,"w"))' "$R/data/hmgapi/mods/$id/mod.json" "$v"
        sig sign "$R/data/hmgapi/mods/$id" "$k" > /dev/null
    done
    python3 - "$C/mod.json" "$R/data/hmgapi" "$(sig uuid "$D/a.key")" <<'PY3'
import json, os, sys, time
mod, root, uuid = json.load(open(sys.argv[1])), sys.argv[2], sys.argv[3]
en = {k: mod[k] for k in ("id", "name", "version", "hmgapi", "requires", "conflicts", "replaces", "system") if k in mod}
en.update(uuid=uuid, repo=mod["repo"], download=mod["repo"] + "/releases/download/x/x.zip", sha256="0" * 64)
os.makedirs(root + "/catalog", exist_ok=True)
json.dump({"checked": int(time.time() * 1000), "mods": [en]}, open(root + "/catalog/catalog.json", "w"))
json.dump({"authors": {uuid: {"name": "Test"}}}, open(root + "/maps/authors.json", "w"))
PY3
}
steps() { printf '%s' "$out" | python3 -c 'import json,sys; t=sys.stdin.read(); d=json.loads(t[t.index("{"):]); print("ok" if d["ok"] else "not ok", ", ".join(s["action"] + " " + s["id"] for s in d["steps"]), d.get("problems") or "")'; }
owner "$FULL" "$SOLO=0.8.4=$D/a.key"
eng updates
has "standalone 0.8.4's owner is offered the full build" "egmp-aa-ev in place of egmp-aa-ev-standalone" \
    "$(printf '%s' "$out" | python3 -c 'import json,sys; t=sys.stdin.read(); print("; ".join(m["id"] + " in place of " + m["replaces"]["id"] for m in json.loads(t[t.index("{"):])["mods"] if m.get("replaces")))')"
eng catalog-plan egmp-aa-ev
has "... in one go, the standalone build taken out" "ok install egmp-aa-ev, remove egmp-aa-ev-standalone" "$(steps)"
owner "$FULL" "$SOLO=0.8.4=$D/o.key"
eng catalog-plan egmp-aa-ev
hasnt "... but not another author's mod of that name" "remove egmp-aa-ev-standalone" "$(steps)"
fi

[ -f "$T/plan-egmp-aa-ev-NEEV23.USA.0000.V015.012.260507.txt" ] && { echo "--- plan on NEEV23 260507:"; sed 's/^/    /' "$T/plan-egmp-aa-ev-NEEV23.USA.0000.V015.012.260507.txt"; }
exit $fail
