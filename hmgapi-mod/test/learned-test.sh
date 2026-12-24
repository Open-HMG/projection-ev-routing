#!/bin/sh
# The learned values' backup and restore end to end: the real offload.sh with a
# folder for the drive and one for GPM's files, and the real learners
# (LearnedBackupTest gpm) as GPM, one process per start of the head unit.
#   CP=<classpath> sh hmgapi-mod/test/learned-test.sh   (run.sh does)
# UNIT_SH: the shell to run offload.sh with (default sh)
set -e
cd "$(dirname "$0")/../.."
T=$(mktemp -d); trap 'rm -rf "${T:?}"' EXIT
F=$T/files D=$T/usb0/egmp-aa-ev-logs D2=$T/usb1/egmp-aa-ev-logs
B=$D/learned-NEEV.txt
mkdir -p "$T/bin" "$F/evlog" "$D"
cat > "$T/bin/hmgapid" <<SH
#!/bin/sh
[ "\$1" = usb ] && [ -d "$D" ] && echo "$D"
[ "\$1" = usb ] && [ -d "$D2" ] && echo "$D2"
[ "\$1" = setting-get ] && cat "$T/settings" 2>/dev/null
exit 0
SH
printf '#!/bin/sh\necho "$*" >> "%s/toasts"\n' "$T" > "$T/bin/am"
chmod 755 "$T/bin/hmgapid" "$T/bin/am"
fail=0
check() { if eval "$2"; then echo "ok    $1"; else echo "FAIL  $1"; fail=1; fi; }
gpm() { java -cp "$CP" com.google.android.projection.protocol.LearnedBackupTest gpm "$F" "${2:-NEEV}" "${1:-on}" >> "$T/gpm" 2>&1; }
pass() { PATH="$T/bin:$PATH" EVLOG_SRC="$F/evlog" EVLOG_POLL_S=0 EVLOG_PASSES=1 ${UNIT_SH:-sh} hmgapi-mod/scripts/offload.sh >> "$T/out" 2>&1; }
restored() { grep -c "had learned about this car was restored" "$T/toasts" 2>/dev/null || true; }
wipe() { rm -rf "${T:?}/files" && mkdir -p "$F/evlog"; }
clear_drive() { rm -rf "${T:?}/usb0/egmp-aa-ev-logs" && mkdir -p "$D"; }
learned() {
    echo "72431 1" > "$F/capacity_wh"
    echo "${1:-18.42 19}" > "$F/road_scale"
    printf '1.9 2\n0.0 0\n0.95 1\n1.9 2\n1.9 2\n1.9 2\n1.8 2\n0.9 1\n0.0 0\n0.0 0\n0.0 0\n' > "$F/charge_curve"
}
same() { cmp -s "$F/road_scale" "$T/want/road_scale" && cmp -s "$F/charge_curve" "$T/want/charge_curve"; }

# ---- round trip
gpm; pass
check "nothing learned yet: nothing written to the drive" '[ -z "$(ls -A "$D")" ]'
learned; cp -R "$F" "$T/want"
gpm; pass
check "backed up" 'grep -q "^road_scale=18.42 19$" "$B" && cmp -s "$F/learned_backup" "$B"'
check "no temp files left" '[ "$(ls -A "$D")" = learned-NEEV.txt ]'
cp "$B" "$T/good"
wipe
pass
check "Android Auto app not up yet: nothing done" 'cmp -s "$T/good" "$B" && [ -z "$(ls "$F" | grep learned)" ]'
echo "63000 1" > "$F/capacity_wh"     # learned within seconds of the first start
gpm; pass
check "wiped car: handed over, and the drive's backup not touched" 'cmp -s "$T/good" "$F/learned_restore" && cmp -s "$T/good" "$B"'
pass
check "... nor while the app hasn't answered" 'cmp -s "$T/good" "$B"'
gpm; pass
check "restored: the learners' files as they were" same
check "... beside the capacity the car had" '[ "$(cat "$F/capacity_wh")" = "63000 1" ]'
check "one pop-up" '[ "$(restored)" = 1 ]'
check "then backed up again, with the car's capacity" 'grep -q "^capacity_wh=63000 1$" "$B" && grep -q "^road_scale=18.42 19$" "$B"'
gpm; pass
check "nothing more to do: no second pop-up, no files left over" '[ "$(restored)" = 1 ] && [ -z "$(ls -A "$F" | grep "restore\|tmp")" ] && [ "$(ls -A "$D")" = learned-NEEV.txt ]'

# ---- the drive pulled right after the hand-over
wipe; cp "$T/good" "$B"; gpm; pass
mv "$D" "$T/pulled"; gpm; pass
check "drive pulled after the hand-over: restored all the same" 'same && [ "$(restored)" = 2 ]'
mv "$T/pulled" "$D"

# ---- wrong model
wipe; cp "$T/good" "$B"; gpm on CVEV; pass
check "another model's backup: left alone, not handed over" 'cmp -s "$T/good" "$B" && [ ! -e "$F/learned_restore" ]'
wipe; clear_drive; cp "$T/good" "$D/learned-CVEV.txt"; gpm on CVEV; pass; gpm on CVEV; pass
check "... nor restored under this model's name" '[ ! -e "$F/road_scale" ] && [ "$(restored)" = 2 ] && grep -q "from another model" "$T/out"'

# ---- corrupt and oversized files
clear_drive; sed 's/^road_scale=18.42/road_scale=17.42/' "$T/good" > "$B"
wipe; gpm; pass; gpm; pass
check "a changed digit: not restored" '[ ! -e "$F/road_scale" ] && grep -q "the file is damaged" "$T/out"'
(cat "$T/good"; dd if=/dev/zero bs=1024 count=2048 2>/dev/null | tr '\0' 'x') > "$B"
wipe; gpm; pass
check "2 MB: not handed over" '[ ! -e "$F/learned_restore" ] && [ ! -e "$F/road_scale" ]'
learned; gpm; pass
check "... and replaced once there is something to back up" 'cmp -s "$F/learned_backup" "$B"'

# ---- values of its own
wipe; cp "$T/good" "$B"; learned "1.1 1"; gpm; pass; gpm; pass
check "the car's own values stay" '[ "$(cat "$F/road_scale")" = "1.1 1" ] && [ "$(restored)" = 2 ]'
check "... are the backup now" 'grep -q "^road_scale=1.1 1$" "$B"'
check "... and the older one, learned from more, is kept beside it" 'cmp -s "$T/good" "$D/learned-NEEV-previous.txt"'
echo "2.2 2" > "$F/road_scale"; gpm; pass
check "more learned: only the current backup changes" 'grep -q "^road_scale=2.2 2$" "$B" && cmp -s "$T/good" "$D/learned-NEEV-previous.txt"'
sed 's/v1$/v2/' "$T/good" > "$B"; gpm; pass
check "a later version's backup is kept too" 'grep -q "v2$" "$D/learned-NEEV-previous.txt" && cmp -s "$F/learned_backup" "$B"'

# ---- reset twice: the best backup stays the one put aside
clear_drive; cp "$T/good" "$B"; wipe; learned "3.3 3"; gpm; pass
wipe; learned "1.1 1"; gpm; pass
check "a second reset: the backup put aside is still the one learned from the most" 'grep -q "^road_scale=1.1 1$" "$B" && cmp -s "$T/good" "$D/learned-NEEV-previous.txt"'

# ---- two drives
clear_drive; mkdir -p "$D2"; wipe; learned "5.5 5"; rm "$F/charge_curve"; gpm; cp "$F/learned_backup" "$B"
cp "$T/good" "$D2/learned-NEEV.txt"; wipe; : > "$T/toasts"; gpm; pass
check "two drives: the backup learned from more is handed over, whichever drive is first" 'cmp -s "$T/good" "$F/learned_restore"'
gpm; pass
check "... and restored" 'same && [ "$(restored)" = 1 ]'
clear_drive; cp "$T/good" "$B"; wipe; learned "5.5 5"; rm "$F/charge_curve"; gpm; cp "$F/learned_backup" "$D2/learned-NEEV.txt"; wipe; gpm; pass
check "... the other way round too" 'cmp -s "$T/good" "$F/learned_restore"'
gpm; pass
# the better one refused (damaged): the other drive's still gets its turn
sed 's/^road_scale=18.42/road_scale=17.42/' "$T/good" > "$B"
wipe; learned "5.5 5"; rm "$F/charge_curve"; gpm; cp "$F/learned_backup" "$D2/learned-NEEV.txt"; wipe; gpm
echo 0 > "$T/n"
cat > "$T/bin/sleep" <<SH
#!/bin/sh
cd "$PWD" && java -cp "$CP" com.google.android.projection.protocol.LearnedBackupTest gpm "$F" NEEV on >> "$T/gpm" 2>&1
SH
chmod 755 "$T/bin/sleep"
PATH="$T/bin:$PATH" EVLOG_SRC="$F/evlog" EVLOG_POLL_S=0 EVLOG_PASSES=4 ${UNIT_SH:-sh} hmgapi-mod/scripts/offload.sh >> "$T/out" 2>&1
rm "$T/bin/sleep" "$T/n"
check "... a damaged one isn't tried for ever: the other drive's is restored" 'grep -q "^5.5 5" "$F/road_scale"'
rm -rf "${T:?}/usb1"; : > "$T/toasts"; echo "AA EV: what the mod had learned about this car was restored" > "$T/toasts"; echo "AA EV: what the mod had learned about this car was restored" >> "$T/toasts"

# ---- learning off
clear_drive; wipe; learned; gpm; pass; cp "$B" "$T/before"
gpm off; pass
check "learning off: the car forgets, the drive's backup stays" '[ ! -e "$F/road_scale" ] && [ ! -e "$F/learned_backup" ] && cmp -s "$T/before" "$B"'
gpm; pass; gpm; pass
check "on again: not restored" '[ ! -e "$F/road_scale" ] && [ ! -e "$F/charge_curve" ] && [ "$(restored)" = 2 ]'

# ---- the drive pulled mid-write, and mid-read
clear_drive; wipe; learned; gpm; pass; cp "$B" "$T/before"
echo "19.4 20" > "$F/road_scale"; gpm
cat > "$T/bin/cp" <<'SH'
#!/bin/sh
dd if="$1" of="$2" bs=20 count=2 2>/dev/null
exit 1
SH
chmod 755 "$T/bin/cp"; pass
check "write cut off: the old backup is whole, nothing half-written" 'cmp -s "$T/before" "$B" && [ "$(ls -A "$D")" = learned-NEEV.txt ] && grep -q "backup to .* failed" "$T/out"'
printf '#!/bin/sh\nmv "%s" "%s"\nexit 1\n' "$D" "$T/pulled" > "$T/bin/cp"; pass
check "drive gone mid-write: the car's values stay, its folder isn't made again" '[ "$(cat "$F/road_scale")" = "19.4 20" ] && [ ! -e "$D" ] && cmp -s "$T/before" "$T/pulled/learned-NEEV.txt"'
rm "$T/bin/cp"; mv "$T/pulled" "$D"; pass
check "back in: brought up to date" 'cmp -s "$F/learned_backup" "$B"'
dd if="$T/good" of="$B" bs=60 count=1 2>/dev/null
wipe; gpm; pass; gpm; pass
check "half a backup: not restored" '[ ! -e "$F/capacity_wh" ] && [ ! -e "$F/road_scale" ]'
# (each pass is a new service here, so the half is offered, and refused, once more)
cp "$T/good" "$B"; pass; gpm; pass; gpm; pass
check "the whole one after it is" 'same && [ "$(restored)" = 3 ]'

# ---- EV logs to a USB drive only: the feed's loop does it too, once a minute
clear_drive
echo '{"ev_log_usb_only": true}' > "$T/settings"
printf '#!/bin/sh\necho "B 1 egmp-NEEV-20261103-"\necho "H # egmp-aa-ev-log v2"\necho E\n' > "$T/bin/logcat"
chmod 755 "$T/bin/logcat"; pass
check "usb only: backed up" 'cmp -s "$F/learned_backup" "$B"'
[ $fail -eq 0 ] || cat "$T/out" "$T/gpm"
exit $fail
