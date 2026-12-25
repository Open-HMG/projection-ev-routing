#!/system/bin/sh
# egmp-aa-ev (HMG-API mod): the "offload" service. Copies EV logs to a USB
# drive (docs/LOGGING.md).
#
# GPM writes one CSV per head-unit "on" period into its own files dir and
# appends to it once a minute (EvDriveLog/EvLogger, running in GPM through
# the mod's hooks). Every POLL_S this copies any log that is new or has grown
# to <drive>/egmp-aa-ev-logs/ on every mounted USB drive that HAS that folder
# (the folder is the opt-in: drives without it are never written to). Which
# drives have it, HMG-API says (mod.json "usb": ["egmp-aa-ev-logs"]). The copy
# goes to a .tmp name, is verified with cmp, then renamed, so a pulled drive
# never ends up with a half-written log. Logs stay on the head unit (capped by
# EvLogger) and are never deleted from here.
#
# With the mod's "EV logs: to a USB drive only" setting (ev_log_usb_only), GPM
# writes no files at all: its logger sends each row to the system log (tag
# EvLogUsb, see EvUsbFeed.java for the lines) and this script appends them to
# a file in the drive's folder, so nothing is written to the head unit. With
# no drive in, the rows are dropped. Logs from before the setting are still
# copied, each time a drive is found.
#
# It also carries the backup of what the mod has learned about the car
# (learned-<model>.txt in the same folder) to the drive, and one the car lacks
# from it: learned_sync, below. GPM makes and checks the text (LearnedBackup).
#
# Runs as root (reading GPM's files, writing the drive). Its output is the
# service's log in HMG-API (hmgapid service-log offload). Only the head unit's
# own toolbox commands (no sed/awk/stat/wc).
# EVLOG_PASSES=N stops after N passes (host sandbox test; unset = forever).

MOD=egmp-aa-ev
FOLDER=egmp-aa-ev-logs
SRC=${EVLOG_SRC:-/data/data/com.google.android.projection.sink/files/evlog}
FILES=${SRC%/*}     # GPM's files dir
POLL_S=${EVLOG_POLL_S:-20}
FEED_TAG=EvLogUsb
MAX_ROWS=20000      # a file on the drive: about 4 MB, as on the head unit
DRIVES="/storage/usb0 /storage/usb1 /storage/usb2 /mnt/media_rw/usb0 /mnt/media_rw/usb1 /mnt/media_rw/usb2"

log() {
    echo "$(date) $1"
}

# the head unit's own pop-up
toast() {
    am broadcast -a com.hkmc.intent.action.TOAST -e com.hkmc.intent.extra.TOAST_MESSAGE "$1" --ez com.hkmc.intent.extra.TOAST_POPUPSHOWING true >/dev/null 2>&1 || true
}

# Look up known CSV names together. Android toolbox prints regular files as
# mode owner group size YYYY-MM-DD HH:MM basename.
file_sizes() {
    local _dir=$1 _mode _owner _group _size _date _time _name
    shift
    (cd "$_dir" && ls -ld "$@") 2>/dev/null |
        while read -r _mode _owner _group _size _date _time _name; do
            case "$_mode:$_date:$_time" in
                -?????????:????-??-??:??:??) ;;
                *) continue ;;
            esac
            case "$_size" in ''|*[!0-9]*) continue ;; esac
            echo -n "${_name##*/}=$_size "
        done
}

# 0 when the drive's copy is already current; compare bytes if a size is missing.
up_to_date() {
    local _name=${1##*/} _src_sizes=$3 _dst_sizes=$4 _size
    [ -f "$2" ] || return 1
    case "$_src_sizes" in
        *" $_name="*)
            _size=${_src_sizes#*" $_name="}
            _size=${_size%% *}
            case "$_dst_sizes" in
                *" $_name=$_size "*) return 0 ;;
                *" $_name="*) return 1 ;;
            esac
            ;;
    esac
    cmp "$1" "$2" >/dev/null 2>&1
}

copy_batch() {
    local _dst=$1 _n _f _tmp _src_sizes= _dst_sizes=
    shift
    # Unusual names are passed alone and use the direct comparison.
    case "$1" in
        *[!A-Za-z0-9_./-]*) ;;
        *)
            _dst_sizes=" $(file_sizes "$_dst" "$@")"
            _src_sizes=" $(file_sizes "$SRC" "$@")"
            ;;
    esac
    for _n do
        _n=${_n#./}
        _f="$SRC/$_n"
        up_to_date "$_f" "$_dst/$_n" "$_src_sizes" "$_dst_sizes" && continue
        _tmp="$_dst/.$_n.tmp"
        rm -f "$_tmp" 2>/dev/null
        if cp "$_f" "$_tmp" 2>/dev/null && cmp "$_f" "$_tmp" >/dev/null 2>&1 \
                && mv "$_tmp" "$_dst/$_n" 2>/dev/null; then
            COPIED=$((COPIED + 1))
        else
            rm -f "$_tmp" 2>/dev/null
            log "copy failed: $_n -> $_dst"
            FAILED=$((FAILED + 1))
        fi
    done
}

# Copy new/grown logs in bounded batches to keep command lines short.
offload_to() {
    local _dst="$1/$FOLDER" _f _n
    COPIED=0
    FAILED=0
    set --
    for _f in "$SRC"/*.csv; do
        # Files the logger hasn't made readable stay private to GPM.
        [ -f "$_f" ] && [ -r "$_f" ] || continue
        _n=./${_f##*/}
        case "$_n" in
            *[!A-Za-z0-9_./-]*) copy_batch "$_dst" "$_n"; continue ;;
        esac
        set -- "$@" "$_n"
        if [ "$#" -eq 128 ]; then
            copy_batch "$_dst" "$@"
            set --
        fi
    done
    [ "$#" -eq 0 ] || copy_batch "$_dst" "$@"
    if [ "$COPIED" -gt 0 ]; then
        sync
        log "copied $COPIED log(s) to $_dst"
    fi
}

# drive removed: announce again on the next insertion (no sed on the unit)
forget() {
    local _w _new=" "
    for _w in $ANNOUNCED; do
        [ "$_w" = "$1" ] || _new="$_new$_w "
    done
    ANNOUNCED=$_new
}

# One pop-up per drive insertion (the first pass that sees the folder), so a
# session still logging with a drive in (cars with two data ports) can't
# keep popping up. ANNOUNCED holds the drives seen since they were inserted.
ANNOUNCED=" "
announce() {
    case "$ANNOUNCED" in *" $1 "*) return 0 ;; esac
    ANNOUNCED="$ANNOUNCED$1 "
    if [ "$FAILED" -gt 0 ]; then
        toast "AA EV logs: $COPIED copied, $FAILED failed. See the mod log in HMG-API."
    elif [ "$COPIED" -gt 0 ]; then
        toast "AA EV logs: $COPIED copied to the USB drive (egmp-aa-ev-logs). Safe to remove."
    else
        toast "AA EV logs: the USB drive is already up to date."
    fi
}

# The drives that have the folder: HMG-API's answer (mod.json "usb"), or a
# look at the usual mount points when hmgapid doesn't answer.
folders() {
    local _l _d
    _l=$(hmgapid usb "$MOD" 2>/dev/null)
    if [ $? -eq 0 ]; then
        echo "$_l"
        return
    fi
    for _d in $DRIVES; do
        [ -d "$_d/$FOLDER" ] && echo "$_d/$FOLDER"
    done
}

# ---- what the mod has learned about the car: backup and restore ----
#
# GPM (LearnedBackup.java) keeps learned_backup in its files dir: the backup's
# text, there only while "Learn this car" is on. When the drive's file has a
# value the car lacks, it's handed to GPM as learned_restore, and nothing is
# written to a drive until GPM has answered (learned_restored) and deleted it,
# so a car that has just been wiped can't replace a good backup first. GPM does
# the checking and gives the values to the learners: this script never writes
# their files. The formats and limits here only bound what is read.

NL='
'
LEARNED_MAGIC="# egmp-aa-ev-learned v"
LEARNED_MAX=4096    # LearnedBackup.MAX_BYTES
LEARNED_BAD="*[!A-Za-z0-9 .:;=+#_$NL-]*"
OFFERED=            # the last text handed to GPM: not again after its answer

# T: a backup's text; 1 when it can't be read, 2 when it can't be a backup.
# Never reads more than 5 KB of a file from a drive.
read_learned() {
    T=$(dd if="$1" bs=1024 count=5 2>/dev/null) || return 1
    [ "${#T}" -le "$LEARNED_MAX" ] || return 2
    case "$T" in
        $LEARNED_BAD) return 2 ;;
        "$LEARNED_MAGIC"*) return 0 ;;
    esac
    return 2
}

# V: the value of key $2 in the text $1, empty when it has none
value_of() {
    V="$NL$1$NL"
    case "$V" in
        *"$NL$2="*)
            V=${V#*"$NL$2="}
            V=${V%%"$NL"*}
            ;;
        *) V= ;;
    esac
}

# N: how much key $2 was learned from (road_scale "<sum> <n>", charge_curve "<sum> <n>;...")
count_of() {
    value_of "$1" "$2"
    N=${V%%;*}
    N=${N##* }
    case "$N" in ''|*[!0-9]*|???????*) N=0 ;; esac
}

# the text $1 has a value that $2 lacks
has_more_values() {
    local _k
    for _k in capacity_wh road_scale charge_curve; do
        value_of "$1" "$_k"
        [ -n "$V" ] || continue
        value_of "$2" "$_k"
        [ -n "$V" ] || return 0
    done
    return 1
}

# the text $1 was learned from more than $2, or is a later version's
worth_keeping() {
    local _k _n
    case "$1" in "${LEARNED_MAGIC}1$NL"*) ;; *) return 0 ;; esac
    for _k in road_scale charge_curve; do
        count_of "$1" "$_k"
        _n=$N
        count_of "$2" "$_k"
        [ "$_n" -gt "$N" ] && return 0
    done
    return 1
}

# Hand the text $1 to GPM: a new file (set -C: never through a link), renamed when whole.
offer_learned() {
    local _tmp="$FILES/.learned_restore.tmp"
    rm -f "$_tmp" 2>/dev/null
    if (umask 022; set -C; echo "$1" > "$_tmp") 2>/dev/null && [ "$(cat "$_tmp" 2>/dev/null)" = "$1" ] \
            && mv "$_tmp" "$FILES/learned_restore" 2>/dev/null; then
        OFFERED=$1
        return 0
    fi
    rm -f "$_tmp" 2>/dev/null
    return 1
}

# GPM's answer to an offered backup, with or without the drive still in
learned_result() {
    local _r=
    [ -f "$FILES/learned_restored" ] || return 0
    read -r _r < "$FILES/learned_restored"
    rm -f "$FILES/learned_restored"
    case "$_r" in *[!A-Za-z0-9\ _:,.-]*) _r="unreadable answer" ;; esac
    log "learned values: $_r"
    case "$_r" in
        "restored "*) toast "AA EV: what the mod had learned about this car was restored from the USB drive." ;;
    esac
}

# another drive than folder $1 has a backup (file name $2) learned from more than the text $3,
# with a value the car ($4) lacks: that one goes first
better_elsewhere() {
    local _o
    for _o in $(folders); do
        [ "$_o" != "$1" ] && [ -f "$_o/$2" ] && read_learned "$_o/$2" || continue
        [ "$T" != "$OFFERED" ] && has_more_values "$T" "$4" || continue
        worth_keeping "$T" "$3" && ! worth_keeping "$3" "$T" && return 0
    done
    return 1
}

# The backup in the drive's folder $1: hand it to GPM, or bring it up to date.
learned_sync() {
    local _dst=$1 _own _model _file _stick= _tmp
    [ -f "$FILES/learned_backup" ] || return 0      # learning is off, or GPM isn't up yet
    [ -e "$FILES/learned_restore" ] && return 0     # GPM hasn't answered yet
    read_learned "$FILES/learned_backup" || return 0
    _own=$T
    value_of "$_own" model
    _model=$V
    case "$_model" in ''|*[!A-Za-z0-9]*) return 0 ;; esac
    _file="$_dst/learned-$_model.txt"
    if [ -f "$_file" ]; then
        cmp "$FILES/learned_backup" "$_file" >/dev/null 2>&1 && return 0
        read_learned "$_file"
        case $? in
            0) _stick=$T ;;
            1) return 0 ;;      # the drive is going, or bad
            *) ;;               # not a backup: replaced below
        esac
        if [ -n "$_stick" ] && [ "$_stick" != "$OFFERED" ] && has_more_values "$_stick" "$_own"; then
            better_elsewhere "$_dst" "learned-$_model.txt" "$_stick" "$_own" && return 0
            if offer_learned "$_stick"; then
                log "learned values: $_file handed to the Android Auto app"
            else
                log "learned values: can't hand over $_file"
            fi
            return 0
        fi
    fi
    # nothing learned yet: nothing to back up
    has_more_values "$_own" "" || return 0
    _tmp="$_dst/.learned-$_model.txt.tmp"
    rm -f "$_tmp" 2>/dev/null
    if cp "$FILES/learned_backup" "$_tmp" 2>/dev/null && cmp "$FILES/learned_backup" "$_tmp" >/dev/null 2>&1; then
        # put aside only a backup learned from more than the car has, and than the one put aside before
        if [ -n "$_stick" ] && worth_keeping "$_stick" "$_own" && { ! read_learned "$_dst/learned-$_model-previous.txt" || worth_keeping "$_stick" "$T"; }; then
            mv "$_file" "$_dst/learned-$_model-previous.txt" 2>/dev/null && log "learned values: the drive's older backup kept as learned-$_model-previous.txt"
        else
            _stick=
        fi
        # the older backup is still there under its own name: it couldn't be put aside
        if { [ -z "$_stick" ] || [ ! -e "$_file" ]; } && mv "$_tmp" "$_file" 2>/dev/null; then
            sync
            log "learned values backed up to $_file"
            return 0
        fi
    fi
    rm -f "$_tmp" 2>/dev/null
    log "learned values: backup to $_dst failed"
}

# ---- "USB drive only": the rows from the system log to the drive ----

# The owner's saved settings (only what they changed): USB only is on when
# ev_log_usb_only is true and ev_log isn't false.
usb_only() {
    case "$(hmgapid setting-get 2>/dev/null)" in
        *'"ev_log": false'*|*'"ev_log":false'*) return 1 ;;
        *'"ev_log_usb_only": true'*|*'"ev_log_usb_only":true'*) return 0 ;;
    esac
    return 1
}

# HB_*: the header block being read; HDR_*: the last complete one;
# CUR_*: the file being written (CUR_ID: the period its rows belong to)
HB_OPEN= HB_ID= HB_PREFIX= HB_TEXT=
HDR_ID= HDR_PREFIX= HDR_TEXT=
CUR_FILE= CUR_DIR= CUR_ID= CUR_ROWS=0
NODRIVE=0 FEED_DRIVE=

# a new file for period $1 on the first drive that has the folder; 1 if none
open_file() {
    local _f _dst= _d _seq=1 _n
    for _f in $(folders); do
        _dst=$_f
        break
    done
    [ -n "$_dst" ] && [ -d "$_dst" ] || return 1
    _d=${_dst%/*}
    # the head unit's own logs first, so a new file never takes one's name
    offload_to "$_d"
    while true; do
        case ${#_seq} in
            1) _n=00$_seq ;;
            2) _n=0$_seq ;;
            *) _n=$_seq ;;
        esac
        _n=$HDR_PREFIX$_n.csv
        [ -e "$_dst/$_n" ] || [ -e "$SRC/$_n" ] || break
        _seq=$((_seq + 1))
    done
    if ! echo "$HDR_TEXT" 2>/dev/null > "$_dst/$_n"; then
        log "can't write $_dst/$_n"
        return 1
    fi
    CUR_DIR=$_dst
    CUR_FILE=$_dst/$_n
    CUR_ID=$1
    CUR_ROWS=0
    NODRIVE=0
    log "logging to $CUR_FILE"
    if [ "$FEED_DRIVE" != "$_d" ]; then
        FEED_DRIVE=$_d
        toast "AA EV logs: logging to the USB drive (egmp-aa-ev-logs). Turn the car off before removing it."
    fi
}

# one row of period $1 to the drive
write_row() {
    if [ -n "$CUR_FILE" ]; then
        if [ ! -d "$CUR_DIR" ]; then
            log "the drive is gone: $CUR_DIR"
            CUR_FILE=
            FEED_DRIVE=
        elif [ "$1" != "$CUR_ID" ] || [ "$CUR_ROWS" -ge "$MAX_ROWS" ]; then
            CUR_FILE=
        fi
    fi
    if [ -z "$CUR_FILE" ]; then
        # no drive: look on the first row, then every 4th (rows come every 5 s)
        NODRIVE=$((NODRIVE + 1))
        [ $((NODRIVE % 4)) = 1 ] || return 0
        open_file "$1" || return 0
    fi
    if echo "$2" 2>/dev/null >> "$CUR_FILE"; then
        CUR_ROWS=$((CUR_ROWS + 1))
    else
        log "write failed: $CUR_FILE"
        CUR_FILE=
        FEED_DRIVE=
    fi
}

# one line of the feed (EvUsbFeed.java: B <period> <prefix>, H <header line>, E, R <period> <row>)
feed() {
    local _rest _id
    case "$1" in
        *\\*) ;;
        "B "*)
            _rest=${1#B }
            HB_ID=${_rest%% *}
            HB_PREFIX=${_rest#* }
            HB_TEXT=
            HB_OPEN=1
            # the prefix becomes a file name: egmp-<model>-<date>-
            case "$HB_PREFIX" in
                egmp-*-) ;;
                *) HB_OPEN= ;;
            esac
            case "$HB_PREFIX" in
                *[!A-Za-z0-9-]*) HB_OPEN= ;;
            esac
            ;;
        "H "*)
            [ -n "$HB_OPEN" ] || return 0
            if [ -z "$HB_TEXT" ]; then
                HB_TEXT=${1#H }
            else
                HB_TEXT="$HB_TEXT
${1#H }"
            fi
            ;;
        E)
            [ -n "$HB_OPEN" ] && [ -n "$HB_TEXT" ] || return 0
            HB_OPEN=
            HDR_ID=$HB_ID
            HDR_PREFIX=$HB_PREFIX
            HDR_TEXT=$HB_TEXT
            # once a minute: what's written so far is on the drive
            [ -z "$CUR_FILE" ] || sync
            learned_result
            for _id in $(folders); do
                learned_sync "$_id"
            done
            ;;
        "R "*)
            _rest=${1#R }
            _id=${_rest%% *}
            # rows of a period whose header hasn't come yet (it's sent every minute) are skipped
            [ -n "$HDR_TEXT" ] && [ "$_id" = "$HDR_ID" ] || return 0
            write_row "$_id" "${_rest#* }"
            ;;
    esac
}

log "offload started"
if usb_only; then
    log "USB drive only: rows go straight to a drive with the $FOLDER folder, none to the head unit"
    while true; do
        logcat -v raw -s "$FEED_TAG:I" 2>/dev/null | while IFS= read -r _l; do
            feed "$_l"
        done
        [ -z "$EVLOG_PASSES" ] || exit 0
        log "logcat ended: starting it again"
        sleep 5
    done
fi
while true; do
    _have=" "
    learned_result
    for _f in $(folders); do
        _d=${_f%/*}
        _have="$_have$_d "
        offload_to "$_d"
        learned_sync "$_f"
        announce "$_d"
    done
    for _d in $ANNOUNCED; do
        case "$_have" in *" $_d "*) ;; *) forget "$_d" ;; esac
    done
    if [ -n "$EVLOG_PASSES" ]; then
        EVLOG_PASSES=$((EVLOG_PASSES - 1))
        [ "$EVLOG_PASSES" -le 0 ] && exit 0
    fi
    sleep "$POLL_S"
done
