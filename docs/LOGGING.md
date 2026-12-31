# EV log format v2

> **HMG-API mod:** the same logger and format. It starts when the Android Auto app's process starts (HMG-API's hooks, not the smali edits named below), the mod's *EV logs* setting turns it off, and the header's `vin_model` is empty (HMG-API never hands a mod the VIN; `product` says the model). The offload is the mod's `offload` service, which asks HMG-API which drives have the folder.

The format the head unit writes for [ROADMAP item 2](ROADMAP.md#2-ev-logging-for-model-calibration), and that owners submit as a GitHub issue ([EV log submission](https://github.com/Open-HMG/projection-ev-routing/issues/new?template=log-submission.yml), label `ev-log`). `tools/evlog.py` checks, cleans and merges them. EV logs cover driving **and** charging: the head unit logs whenever it is on, with or without Android Auto.

The allowlist of header keys and columns is in [`tools/evlog_schema.json`](../tools/evlog_schema.json), loaded by `tools/evlog.py`. To add a field, add it there (and here); old parsers keep working because unknown columns are ignored.

v2 is a superset of v1: same header keys plus `sample_s`, same columns plus the ones marked *v2* below. Readers accept both (`accept_magic` in `schema.json`); a cleaned file keeps its own magic line.

## On the head unit

- **Always on.** `EvDriveLog` starts with the GPM process at boot (GPM is a persistent system app; hooks in `StartReceiver.onReceive` and `GalReceiverService.onCreate`, see `tools/patch_gpm_smali.py`) and runs until the head unit sleeps or powers off. It does not depend on Android Auto: the energy-model sender (`EvModelSender`) still runs only during Android Auto sessions, and `aa_active` says whether one was running. There is no switch.
- **One file per head-unit "on" period.** A new file starts when GPM starts, and again after a gap of more than 30 s between samples (the head unit was asleep). `t_s`, `odo_delta_km` and `alt_delta_m` count from the start of the file.
- **Sampling.** Every 1 s: BMS energy (HEV 0x31) and speed. Every 5 s one row: the 1 s samples aggregated (`speed_avg_kph`, `speed_max_kph`, `energy_rate_w`, last `speed_kph`) plus every other signal read once.
- **Buffered writes.** Rows are kept in memory and appended to the file once a minute, and on a clean stop (`GalReceiverService.onDestroy`, Android's shutdown broadcast). If the head unit loses power without a shutdown, up to a minute of rows is lost. If the folder can't be written, up to 256 KB of rows stay in memory (oldest dropped first).
- **Hard caps.** A file never grows past 4 MB (the log continues in the next file of the same period, with a fresh header). The folder (`/data/data/com.google.android.projection.sink/files/evlog/`) never holds more than **100 MB**: before every write the oldest files (by name: date, then sequence) are deleted until the total after the write fits. The file being written is never deleted to make room for itself.
- **Size.** A row is about 150–200 bytes, so about 110–150 KB per hour the head unit is on (720 rows), about 3.5 MB per 24 h. 100 MB holds roughly 700 hours.
- **Copying.** The offload service (`offload` in the HMG-API mod, `evlog-offload` in the NEMESIS package) copies new and grown files to `<usb drive>/egmp-aa-ev-logs/` when a drive with that folder is plugged in. The file being written grows once a minute, so with a drive left in it is copied again after each append. A head-unit pop-up confirms it once per insertion ("N copied … Safe to remove", or "already up to date"). On the 2022 Ioniq 5 the phone and the drive share the one USB data port, so plug the drive in after a drive or a charge. Logs are never deleted by the copy.
- **Learning doesn't need the log (HMG-API mod).** `RoadLearn` and `ChargeLearn` learn from the same rows. With *EV logs* off and *Learn this car* on, the rows are still built every 5 s and nothing is written (`EvDriveLog.OUT_NONE`). Up to 0.8.3, turning the log off also stopped the learning.
- **To a USB drive only (HMG-API mod, `ev_log_usb_only`).** Nothing is written to the head unit. The mod's `offload` service already writes the drive, as root, so the logger hands it the rows through the system log, which lives in memory (tag `EvLogUsb`, `EvUsbFeed.java`): the service reads it with `logcat` and appends the rows to a file in the drive's `egmp-aa-ev-logs` folder:
  - Lines: `B <period> <prefix>` starts a header block, `H <header line>` for each of its lines, `E` ends it, `R <period> <row>` is one row. The block is sent when a head-unit "on" period starts and again every minute, so a drive plugged in mid-drive (or a service that started late) has the header within a minute. Rows of a period whose header hasn't been seen are skipped.
  - Files: the same format and names as on the head unit. A new file per period, after 20,000 rows (about 4 MB), and when a drive is plugged in. The sequence number is the first one free on the drive and on the head unit; logs already on the head unit are copied to the drive first, so a new file never takes one's name. Files on the drive are never deleted, and there is no folder cap there.
  - With no drive with the folder, rows are dropped. The service looks for a drive on the first row and then every 4th (20 s). It writes to the first drive that has the folder.
  - `sync` runs once a minute (with each header block). Pulling the drive with the car on can lose up to the last minute; a pop-up at the first row says to turn the car off first.
  - `HMG-API` doesn't keep these lines: `EvLogUsb` isn't one of the mod's `logs` tags. The system log is shared with every app on the head unit, so the service only takes a file-name prefix of the form `egmp-<letters, digits>-<date>-`.
  - **Not tested on a car yet.**
- **Load.** Two binder reads per second (HEV energy, hscan speed), about 40 per 5 s row (HEV flags, DATC, nav packet every 4 s), one GPS last-fix lookup per row, and a passive BCM listener. Reads shared with the energy-model sender are cached (`EvCar`), so the two don't read the same signal twice. The DATC service writes one debug logcat line per climate read.

## Learned values backup

*HMG-API mod only; not tested on a car yet.* The `offload` service also keeps `learned-<product-short>.txt` in the drive's `egmp-aa-ev-logs` folder: what the mod has learned about the car, for a head unit that is wiped later ([how owners use it](../README.md#keeping-what-the-mod-has-learned)). It isn't an EV log: `tools/evlog.py` doesn't read it, and it isn't needed in a log issue.

```
# egmp-aa-ev-learned v1
model=NEEV
capacity_wh=72431 1
road_scale=18.42 19
charge_curve=1.9 2;0.0 0;0.95 1;1.9 2;1.9 2;1.9 2;1.8 2;0.9 1;0.0 0;0.0 0;0.0 0
crc32=<8 hex digits>
```

- `model` is `<product-short>`. Then one line per learned value, as the learner's own file has it with its lines joined by `;`; a value not learned yet has no line. `crc32` is of everything before that line. 4 KB at most. No VIN, serial number, date or place.
- **Who does what.** `LearnedBackup.java`, in the Android Auto app, writes the text to `learned_backup` in the app's files folder once a minute if it changed (only with *Learn this car* on), and checks and restores. The service only carries files: it never writes a learner's file, so the files keep the app's ownership.
- **Backup.** Written to a temporary name, compared, then renamed, as the logs are. Nothing is written until something is learned.
- **Restore.** When the drive's file has a value the car lacks, the service puts it in the app's folder as `learned_restore` and writes no backup until the app has answered in `learned_restored`, so a wiped car can't replace a good backup first. With several drives in, the one learned from more goes first. The app checks the size, version, checksum, model and every value with the learners' own checks, and refuses the whole file if one fails. Each learner then takes its value only while it has none, under its own lock. The values in use by a running Android Auto session (road load, charge curve) change at the next one.
- **Learning turned off.** If that deleted something, `learned_forgotten` stays in the app's folder and nothing is restored after that.
- **`learned-<product-short>-previous.txt`:** the drive's earlier file, kept when it was learned from more highway stretches or DC stops than the car has now, or came from a later version. A file already there is replaced only by one learned from more. Never used for a restore.

## File

- UTF-8, `\n` line endings.
- Name: `egmp-<product-short>-<YYYYMMDD>-<seq>.csv`, e.g. `egmp-NEEV-20261029-001.csv`. `<product-short>` is the first dot-separated part of `product` (`NEEV`); `<YYYYMMDD>` is `date` (`00000000` if the head unit's clock wasn't set); `<seq>` counts files from 1, at least three digits. The cleaners name their output this way, so an original file name never ends up in a submission.

```
# egmp-aa-ev-log v2
# product=NEEV.USA.0000.V015.012.260507
# device=wp_daudioplus_neev_us
# vin_model=KM8KRDAFN
# pkg=aa.ev.model 0.2.1
# model_capacity_wh=77400
# capacity_source=bms
# road_scale=1.0
# road_scale_n=0
# charge_scale=1.0 1.0 1.0 1.0 1.0 1.0 1.0 1.0 1.0 1.0
# charge_sessions=0
# date=2026-01-17
# period_s=5
# sample_s=1
t_s,soc_half_pct,energy_wh,capacity_wh,avlbl_enrg_raw,...
0,120,39740,63200,19870,...
5,120,39734,63200,19867,...
```

Full example: [`tools/testdata/sample-ev-log.csv`](../tools/testdata/sample-ev-log.csv) (synthetic).

## Header

Lines starting with `# `, each `# key=value`. The first line is exactly `# egmp-aa-ev-log v2` (or `# egmp-aa-ev-log v1` for older files). The header ends at the first line not starting with `#`. Keys, in this order:

| Key | Value | Example |
|---|---|---|
| `product` | head unit software version | `NEEV.USA.0000.V015.012.260507` |
| `device` | head unit device name | `wp_daudioplus_neev_us` |
| `vin_model` | VIN characters 1–8 plus character 10 (maker, model, body, motor, model year). **Never the full VIN**: no check digit (9), plant (11) or serial number (12–17) | `KM8KRDAFN` |
| `pkg` | logging package and version | `aa.ev.model 0.2.1` (NEMESIS), `egmp-aa-ev 0.3.0 (HMG-API)` |
| `model_capacity_wh` | nominal capacity of the model template, Wh | `77400` |
| `capacity_source` | where `capacity_wh` comes from: `nominal` (new-car value, nothing learned yet) or `bms` (learned from BMS available energy: the energy at 100 % display, energy × (100 − 2.3) ÷ (SOC − 2.3)). Readers should accept other short lower-case values | `bms` |
| `road_scale` | the scale on the model's road load learned on this car (`RoadLearn`; 1 = as shipped, 0.7–1.3). Applies from the next Android Auto session. Optional | `0.94` |
| `road_scale_n` | how many 10 km highway stretches `road_scale` was learned from. Optional | `12` |
| `charge_scale` | the scale on the model's DC charge power learned on this car, per 10 % SOC band from 0–10 % (`ChargeLearn`; 1 = as shipped, 0.25–1.2). Applies from the next Android Auto session. Optional | `0.97 0.97 0.97 0.97 0.97 0.95 0.95 0.96 0.97 0.97` |
| `charge_sessions` | how many DC sessions `charge_scale` was learned from. Optional | `3` |
| `date` | UTC date the file started, `YYYY-MM-DD`. No time of day. Left out if the clock wasn't set | `2026-01-17` |
| `period_s` | row period, s | `5` |
| `sample_s` | *v2*: sampling period inside a row, s | `1` |

There is deliberately no time zone or time of day. `vin_model` is left out if the VIN can't be read.

## Data

After the header: one CSV row of column names, then one row per period. Units are in the column names. Values are numbers (plain decimal; `int` and `0/1` columns as noted), except `model_rev`, a short lower-case hex string. **An empty field means unknown** (not read, invalid, or not applicable, e.g. `road_a_n` outside Android Auto). Columns may appear in any order in a raw log; cleaned logs use the order below (the `tools/evlog_schema.json` order), which is also the logger's order. The last group (`pack_max_c` … `charge_kw`) is reserved: no source on this car yet.

Raw columns (`_raw`) are logged as the car reports them where the unit isn't proven.

### v1 columns

| Column | Type | Meaning |
|---|---|---|
| `t_s` | number, **required** | seconds since the file started; strictly increasing |
| `soc_half_pct` | int | display state of charge, 0.5 % units (HEV 0x19) |
| `energy_wh` | number | current energy for the model: BMS available energy (`avlbl_enrg_raw` × 2), else worked out from the SOC and capacity. Sent to Maps during Android Auto |
| `capacity_wh` | number | usable capacity estimate (sent to Maps during Android Auto) |
| `avlbl_enrg_raw` | number | BMS available energy, HEV 0x31 (same signal as the nav packet's `EV_AVLBL_ENRG`), raw, 2 Wh/unit; the last 1 s sample of the row |
| `out_temp_raw` | number | outside temperature, raw car value |
| `out_temp_c` | number | outside temperature, °C (raw × 0.5 − 40) |
| `pack_min_c` | number | lowest battery module temperature, °C |
| `dte_raw` | number | car's distance to empty, raw (km) |
| `road_a_n` | number | road-load A sent to Maps, N (only while Android Auto runs) |
| `aux_table_c` | number | temperature used for the model table lookup, °C (only while Android Auto runs) |
| `soh_raw` | int | BMS state of health, raw. A health index, not a capacity |
| `model_rev` | hex string `[0-9a-f]{4,16}` | energy model revision, e.g. `3fa9c2d1` |
| `speed_kph` | number | speed at the end of the row (last 1 s sample), km/h |
| `odo_delta_km` | number | distance since the file started, km. **Never the absolute odometer** |
| `trip_batt_raw` | int | HEV 0x58 battery energy used this drive, 0.1 kWh (resets each drive) |
| `trip_clim_raw` | int | HEV 0x42 climate energy this drive, raw (Wh inferred) |
| `trip_ldc_raw` | int | HEV 0x49 12 V / electronics energy this drive, raw |
| `trip_bheat_raw` | int | HEV 0x44 battery heater energy this drive, raw |
| `trip_mot1_raw` | int | HEV 0x47 front motor drive energy this drive, raw |
| `trip_mot2_raw` | int | HEV 0x48 rear motor drive energy this drive, raw |
| `trip_gen1_raw` | int | HEV 0x59 front motor regen energy this drive, raw |
| `trip_gen2_raw` | int | HEV 0x5a rear motor regen energy this drive, raw |
| `hvac_raw` | number | HEV 0x4f live climate power, raw (~20 W/unit, inferred) |
| `charge_state_raw` | int | HEV 0x07 charge state, raw (3 = not charging) |
| `nav_active` | 0/1 | phone navigation active: Android Auto's, or the phone `precond_src` names |
| `nav_rem_m`, `nav_rem_s` | number | navigation distance (m) and time (s) remaining |
| `nav_charger` | 0/1 | the stop being tracked (the next stop) is a charging stop |
| `nav_charger_kw` | number | that stop's charger power, kW |
| `precond_state` | int | battery preconditioning state: `PrecondCore` 0 OFF (the mod's preconditioning setting is off, or the EV isn't an E-GMP; the route is still read for learning) … 8 ERROR ([PRECONDITIONING.md](PRECONDITIONING.md)) |

### v2 columns

| Column | Type | Meaning |
|---|---|---|
| `aa_active` | 0/1 | an Android Auto session (the energy-model sender) was running |
| `energy_rate_w` | number | battery power derived from energy: (last valid `avlbl_enrg_raw` of this row − the last valid one before it) × 2 Wh ÷ the time between those samples, W. **Positive = into the battery (charging), negative = discharge.** The energy signal is coarse (2 Wh steps, updated about once a second, often in bigger jumps), so single rows are noisy: average several rows, or difference `energy_wh` over longer windows |
| `speed_avg_kph` | number | mean of the 1 s speed samples in the row, km/h (hscan `getCarSpeed`, display speed). Empty in the HMG-API build up to 0.8.2 (as are `speed_kph`, `speed_max_kph` and `soh_raw`); `tools/analyze_drive_logs.py` then takes speed from the odometer |
| `speed_max_kph` | number | max of the 1 s speed samples in the row, km/h |
| `alt_delta_m` | number | GPS altitude change since the file started, m (head unit GPS, last fix under 10 s old). Only the altitude is used; no position or fix time is logged |
| `drive_mode_raw` | int | drive mode pushed by the BCM service: 0 default, 1 normal, 2 sport, 3 eco, 4 snow (`BCMConstants.DriveMode`) |
| `bheat_pwr_raw` | int | HEV 0x43 live battery heater power, raw: 100 W per unit, 255 = no value (the column is the raw number, not watts, in every version) |
| `fast_charging_raw` | int | HEV 0x28 FAST_CHARGING, raw |
| `chg_sts_raw` | int | HEV 0x1d CHG_STS, raw |
| `chg_quick_rem_min` | int | HEV 0x0f the car's own estimate of DC charging time remaining, min (matches the dash) |
| `target_soc_ac_half_pct` | int | HEV 0x22 AC charge target, 0.5 % units (200 = 100 %) |
| `target_soc_dc_half_pct` | int | HEV 0x23 DC charge target, 0.5 % units |
| `chg_current_raw` | int | HEV 0x52 charging current, raw |
| `obc_ac_pwr_raw` | int | HEV 0x53 on-board charger AC power, raw |
| `vcms_pwr_raw` | int | HEV 0x6c VCMS charging power display, raw (0x7fff when not charging is logged as empty) |
| `clim_set_raw` | number | climate driver set temperature in the display unit (`clim_unit_raw`) |
| `clim_set_c` | number | the same in °C (converted with the DATC service's own `isUnitCelsius`) |
| `clim_unit_raw` | int | climate temperature unit, raw |
| `clim_blower_raw` | int | main blower level shown, raw |
| `clim_mode_raw` | int | air distribution mode shown (vent / floor / defrost …), raw |
| `clim_ac_raw` | int | A/C indicator, raw |
| `clim_auto_raw` | int | AUTO indicator, raw |
| `clim_op_raw` | int | climate operating state, raw |
| `nav_charger_dep_wh` | number | Maps' planned battery energy on leaving the tracked charging stop, Wh |
| `nav_charger_chg_s` | number | Maps' planned charging time at that stop, s |
| `precond_wait` | string | why preconditioning is waiting (states WAITING, HANDS_OFF, ERROR), empty otherwise; see below |
| `pwr_motor_raw` | int | driving power for the stock consumption screen (HEV MOTER_PWR_AVN), raw |
| `pwr_compressor_raw` | int | electric A/C compressor power (HEV PWR_E_COMPRESSOR), raw |
| `pwr_other_ecu_raw` | int | electronics power (HEV PWR_OTHER_ECU), raw |
| `batt_comp_pwr_raw` | int | A/C compressor power used for battery cooling (HEV DATC_BATTERYCOMPPWRCON_W), raw |
| `can_db_gen` | int | the car's CAN database generation (HMG-API's `framework.HevService.canDbGeneration`): 2 on E-GMP; below 2 the car sends the four above and not `hvac_raw`. Blank while not known (an HMG-API map without the point, the NEMESIS build) |
| `precond_src` | string | whose route the `nav_*` and `precond_*` columns are: `aa` (Google Maps, Android Auto) or `cp` (Apple Maps, CarPlay). Empty without a route |
| `cp_result` | int | CarPlay: what the unit answered to the last EV status sent to the iPhone (0 = sent) |
| `cp_soc_pct` | number | CarPlay: charge sent, % |
| `cp_energy_wh` | number | CarPlay: current energy sent, Wh |
| `cp_capacity_wh` | number | CarPlay: capacity sent, Wh |
| `cp_range_km` | number | CarPlay: range sent, km |
| `cp_aux_w` | number | CarPlay: auxiliary power sent, W |
| `cp_road_factor` | number | CarPlay: what the profile's ten consumption values were multiplied by for this car's learned road load (1 = as bundled) |
| `cp_cold_wh_per_km` | number | CarPlay: what was added to those values for the cold, Wh/km |
| `cp_arrival_wh` | number | CarPlay: the battery energy Apple Maps expects at the next stop, Wh. Only with "Precondition the battery for Apple Maps" on Watch only or On (off by default): otherwise the route isn't read and this stays empty |

The `cp_*` columns are the CarPlay half's (it runs in another process and tells them through the relay service, which the log asks every 10 s). All are empty when no status went out in the last 30 s; one alone is empty when it wasn't known. They are in the HMG-API build only, and logs from before 0.9 don't have them: every tool here reads columns by name.

`precond_wait` is the check that held back the last start attempt. In the HMG-API build the relay service decides, for both phones ([PRECONDITIONING.md](PRECONDITIONING.md)):

| Code | Meaning |
|---|---|
| `no_distance` | Maps hasn't given a distance and time to the charger |
| `at_charger` | already within the arrival distance |
| `too_far` | more than the start window away (`precond_window_min`) |
| `start_limit` | this route's starts are used up (`precond_max_starts`) |
| `journal` | the journal of running requests can't be written, or couldn't be read when the relay service started |
| `status_unreadable` | the car's READY, setting or indicator couldn't be read, or HMG-API didn't answer who has the conditioning |
| `hands_off` | the car is already conditioning, started by someone else |
| `setting_off:<value>` | the car's own **Battery conditioning** EV setting isn't on (HEV `EV_BATTERYCONDITIONING`, 2 = on) |
| `not_ready:<value>` | the car isn't READY (HEV `EV_RDY`, 1 = READY) |
| `indicator:<value>` | the battery conditioning indicator read neither Off nor Active |
| `not_verified` | NEMESIS build only (and HMG-API builds before 0.9.0-beta.3): the car interface check failed |
| `rerouting` | iPhone only: Apple Maps is loading or working out a route, so no start until it guides |
| `old_data` | iPhone only: its last news is over 60 s old, too old to start by |
| `restarted` | a request may have been running for this route when the relay service restarted: no other start on this route |
| `settings_unreadable` | the mod's preconditioning settings couldn't be read yet |
| `refused_warm` | HMG-API refused the start: the pack is warm already (the mod never asks to heat it anyway) |
| `refused_hand` | HMG-API refused it: conditioning was stopped by hand, and automatic starts wait for a manual one or a new drive |
| `refused_timeout` | HMG-API refused it: the car didn't take an earlier start in time, and automatic starts wait for a manual one or a new drive |
| `refused_permission` | HMG-API refused it: the mod isn't allowed the conditioning command |
| `refused` | HMG-API refused it for another reason (in the unit's log) |
| `relay_down` | the relay service, which does the preconditioning, didn't answer for 30 s, or 75 s with no route |

Climate values come from `IDATCService.getVRClimateStatus(flag)` (txn 0x29, a pure getter over the DATC service's caches; flags `DATCFlag` 2, 5, 6, 8, 9, 12, 13). Drive mode comes from a passive `IBCMListener` (the service pushes the cached mode on registration and every change); `getDriveMode()` is never called because it sends a MICOM request and can show the drive-mode pop-up.

### Reserved

| Column | Type | Meaning |
|---|---|---|
| `pack_max_c` | number | highest battery module temperature, °C |
| `batt_v`, `batt_a`, `batt_kw` | number | HV battery voltage, current, power |
| `hvac_w` | number | climate power, W |
| `charging` | 0/1 | charging |
| `charge_kw` | number | charging power, kW |

Not logged because they read invalid on this car (0xffff / 0xff): PTC heater power (HEV 0x41), compressor power (0x2a), eco level (0x08).

## Never in a log

GPS position or any location (only the altitude change since the file started); addresses, place or road names; the full VIN; phone names or identifiers; wall-clock times; the absolute odometer. The logger never writes these. The cleaners still assume a file may have been edited, and keep only what is on the allowlist.

## Parsing rules

Readers must be forward compatible:

- Ignore unknown header keys and unknown columns; treat missing columns as all-empty.
- A file whose first line isn't `# egmp-aa-ev-log v1` or `# egmp-aa-ev-log v2`, or that has no `t_s` column, is unusable.

## Cleaning rules

`evlog.py clean` applies exactly these, and write the result deterministically (cleaning a clean file changes nothing):

1. Header: keep the magic line (v1 or v2) as it is; keep only allowlisted keys whose value matches the key's pattern/number type (`schema.json`); drop free-text comment lines, unknown keys, invalid values and duplicates (first wins). Write kept keys in schema order.
2. Columns: keep only allowlisted columns (first of any duplicate), in schema order.
3. Values: a value that isn't valid for its column type (number: `-?digits[.digits][e±digits]`; int; 0/1; string columns: their pattern) is blanked. Values are trimmed and otherwise copied verbatim.
4. Rows: drop comment lines, rows with more fields than column names, rows with no valid `t_s`, and rows whose `t_s` isn't greater than the previous kept row's.
5. Output: `\n` line endings, no BOM, no quoting.

## Tools

```sh
python3 tools/evlog.py check FILE...       # summary + what clean would remove
                                           # exit 0 clean, 1 needs cleaning, 2 unusable
python3 tools/evlog.py clean IN OUT        # allowlist filter
python3 tools/evlog.py merge DIR OUT.csv   # every *.csv in DIR, cleaned, as one table:
                                           # session id + header fields + columns
sh tools/test_evlog.sh                     # tests
```

`merge` uses the file name as the session id when it follows the naming pattern, otherwise `session<N>`.

Owners submit logs through the issue form `.github/ISSUE_TEMPLATE/log-submission.yml` ([open one](https://github.com/Open-HMG/projection-ev-routing/issues/new?template=log-submission.yml)), attaching the files from the drive as they are; the issue is public. The logger only writes allowlisted fields, so cleaning is a check on submissions rather than a step owners need.
