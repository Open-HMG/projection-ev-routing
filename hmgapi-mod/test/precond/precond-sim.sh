#!/bin/sh
# PrecondSim, the relay service's preconditioning against HMG-API's own Commands and a
# simulated car: once as it is, and once with each safety rule taken out of a copy of the
# sources, when it has to fail (else it wouldn't notice the rule missing).
#   CP=<run.sh's classpath> [SEEDS=4000] sh hmgapi-mod/test/precond/precond-sim.sh
set -e
cd "$(dirname "$0")/../../.."
OUT=$PWD/build/hmgapi-test/precond-sim
SEEDS=${SEEDS:-4000}
PKG=com/google/android/projection/protocol
SIM=com.google.android.projection.protocol.PrecondSim
rm -rf "$OUT" && mkdir -p "$OUT/classes"
javac -nowarn -d "$OUT/classes" -cp "$CP" hmgapi-mod/test/precond/SimCar.java hmgapi-mod/test/precond/PrecondSim.java

# <name>|<file>|<text>|<what it becomes>
python3 - "$OUT" <<'PY'
import os, sys
P = "com/google/android/projection/protocol/"
CORE = "gpm-ev/src/" + P + "PrecondCore.java"
HUB = "hmgapi-mod/shared/src/" + P + "PrecondHub.java"
LOOP = "hmgapi-mod/service/src/" + P + "PrecondLoop.java"
CAR = "hmgapi-mod/service/src/" + P + "RelayVehicle.java"
RULES = [
    ("lease", HUB, "if (now - p.heardAt > LEASE_MS) {", "if (false) {"),
    ("journal-first", CORE, "journal.set(true);", ""),
    ("route-block", LOOP, "hub.block(p.route);", ""),
    ("sticky-owner", HUB, "if (!other.guiding() || may(owner) || !may(other)) {", "if (!other.guiding() || !may(other)) {"),
    ("stop-rule", CAR, "holder == null ? !owned.owned : !holder.equals(mod)", "false"),
    ("default-on", LOOP, "!\"false\".equals(s.get(\"preconditioning\"))", "\"true\".equals(s.get(\"preconditioning\"))"),
    ("ask-before-ours", CAR, "        askFirst();\n", ""),
    ("start-policy", LOOP, "|| \"on\".equals(s.get(\"precond_carplay\"))", "|| true"),
    ("age-to-start", HUB, "now - p.f.t > CP_START_AGE_MS", "false"),
    ("age-to-hold", HUB, "now - p.f.t > CP_HOLD_AGE_MS", "false"),
    ("rerouting", HUB, "p == cp && p.f.guide == PrecondFacts.REROUTING", "false"),
    ("new-route-ends-the-old", HUB, "if (newRoute && p == owner) {", "if (false) {"),
    ("late-line", HUB, "if (same && f.seq <= last.seq) {", "if (false) {"),
    ("old-sessions-bye", HUB, "if (p.f == null || !p.f.sid.equals(sid)) {", "if (p.f == null) {"),
    ("began-last", HUB, "cp.beganAt > aa.beganAt ? cp : aa", "aa"),
    ("finished-stop", CORE, "        latched = l;\n", ""),
    ("unknown-distance", CORE, "r != null && (known || route.length() == 0)", "r != null"),
    ("no-stop-named", HUB, "core.noStops(now);", ""),
    ("no-distance-named", HUB, "core.noDistances();", ""),
    ("starts-restored", LOOP, "core.restore(p.route, p.starts, p.done);", ""),
    ("vehicles-record", LOOP, "return held(line) || owned.owned;", "return held(line);"),
    ("permission-stop-again", CAR, "started = true;   // it still runs", "// it still runs"),
    ("broken-off-start", CAR, " || text.contains(\"the car's service failed\")", ""),
]
for name, path, old, new in RULES:
    s = open(path).read()
    assert s.count(old) == 1, "%s: not once in %s: %s" % (name, path, old)
    d = os.path.join(sys.argv[1], "without", name)
    os.makedirs(d)
    open(os.path.join(d, os.path.basename(path)), "w").write(s.replace(old, new))
PY

java -cp "$OUT/classes:$CP" $SIM 0 $((SEEDS / 2)) > "$OUT/a.log" 2>&1 & A=$!
java -cp "$OUT/classes:$CP" $SIM $((SEEDS / 2)) "$SEEDS" > "$OUT/b.log" 2>&1 & B=$!
rc=0
wait $A || rc=1
wait $B || rc=1
cat "$OUT/a.log" "$OUT/b.log"
[ $rc -eq 0 ] || exit 1

without() {
    d=$OUT/without/$1
    mkdir -p "$d/classes"
    javac -nowarn -d "$d/classes" -cp "$CP" -implicit:none "$d"/*.java > "$d/javac.log" 2>&1 || { cat "$d/javac.log"; echo "FAIL  without $1: doesn't compile"; return 1; }
    if java -cp "$d/classes:$OUT/classes:$CP" $SIM 0 200 > "$d/sim.log" 2>&1; then
        echo "FAIL  without $1: the simulation didn't notice"
        return 1
    fi
    grep -q "^FAIL: " "$d/sim.log" || { cat "$d/sim.log"; echo "FAIL  without $1: broke for another reason"; return 1; }
    echo "without $1: noticed ($(grep "^FAIL: " "$d/sim.log" | head -1 | cut -c7-))"
}
set -- $(ls "$OUT/without")
while [ $# -gt 0 ]; do
    PIDS=
    for i in 1 2 3; do
        [ $# -gt 0 ] || break
        without "$1" & PIDS="$PIDS $!"
        shift
    done
    for p in $PIDS; do wait "$p" || rc=1; done
done
exit $rc
