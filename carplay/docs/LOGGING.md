# Logging and diagnostics

## Recommended: HMG-API's problem report

HMG-API 1.1.0-rc.6 and newer can export a focused diagnostic report without a computer:

1. Insert a USB stick and leave it connected.
2. Open **HMG-API → Logs → Record a problem**.
3. Leave **Record new log lines** enabled. The optional crash-dump, Android crash-report and kernel-log switches can normally stay off.
4. Select **Start recording**, reproduce the problem, return to the same page and select **Stop**.
5. Remove the USB stick after HMG-API confirms that the report was saved. The text file is in `HMG-API reports/`.

For a problem that already happened, turn **Record new log lines** off and select **Collect now**. HMG-API also keeps a copy under `/data/hmgapi/public/reports/`, which can be retrieved with adb if USB export is unavailable.

The report includes the head-unit model and software, installed mods, HMG-API state and errors, and selected log lines for CarPlay, Android Auto, audio, Bluetooth, Wi-Fi and HMG-API. HMG-API removes device addresses, phone numbers, VINs, serial numbers, device IDs and GPS positions. CarPlay or Android Auto messages can still contain a phone name or media title, and optional crash reports can contain text the crashed process was handling. Review the file before sharing it.

This feature was added in HMG-API 1.1.0-rc.6. Earlier supported versions can view the log in the HMG-API app but do not have **Record a problem**; update HMG-API when practical.

## What EV Routing logs mean

Battery-profile selection is logged once per service start. Automatic selection reports the BMS energy capacity, selected profile and difference. A manual override identifies itself as the source, as the CarPlay service starts. One this vehicle has no profile for is logged then as `battery capacity setting not used`, and what was used instead follows with the first status; the `battery_capacity_setting=` line before them only repeats the setting. A capacity no bundled profile matches is logged as `battery profile estimated`, with the nearest profile it was scaled from.

An unexpected BMS capacity (the first two reads of one that is then estimated, too) uses HMG-API's error channel and appears red in the log viewer. Identical retry failures are suppressed until the condition changes. The error reports the nearest profile, difference and ±1,000 Wh tolerance when applicable.

`status sent: result=0` means the stock native sender accepted the message. It does not independently prove that the iPhone received or accepted it. The recurring status line contains SOC, energy, range, an optional full-range estimate, auxiliary watts/source and the low-battery state.

`next stop:` lines are the combined mod's only, with *Precondition the battery for Apple Maps* on Watch only or On. One is written when the next stop changes, and at most once a minute for its distance. There is no name or place in them:

| Field | Meaning (`-`: the iPhone hasn't said) |
|---|---|
| `state`, `type` | Apple's route state (1 and 6 guiding, 2 arrived, 0 none, others loading or rerouting) and stop type (1 a charger picked by hand, 2 perhaps charging, 3 charging expected, 0 none) |
| `gen` | goes up with every other next stop |
| `dc`, `stations=n [...]` | the highest DC power at this stop, W (0: none), then up to four stations as connector/volts/watts |
| `m`, `s`, `wh` | metres and seconds to it; battery on arrival / on departure / at the end, Wh |
| `asked`, `plain` | route guidance starts that asked for the charging facts, and starts that didn't. Can show up a minute late |
| `odd`, `bad` | fields not in the expected form (bits), and malformed messages |

`next stop: not read` with a number says why the library was left as it is; the rest of CarPlay EV goes on. After two ends of the CarPlay service in a row it stays off by itself: set the setting to Off, restart, then on again and restart.

If the native-library hash is unsupported, the mod stays inactive and logs `CarPlayEV: native hash mismatch; EV routing inactive`. The same line includes `libiap2session.so`'s expected hash, actual hash and an explicit `match` or `MISMATCH` status. An unreadable library is reported as `actual=unavailable status=MISMATCH`. Include that complete line when reporting compatibility problems. `libiap2client.so` is not used or checked.

## Fallbacks for older HMG-API versions

To watch the relevant messages over adb:

```sh
adb logcat -v threadtime -s HMG-API:I CarPlayEV:I AndroidRuntime:E
```

The mod's rotating collector also keeps runtime logs in:

```text
/data/nemesis/logs/carplay.ev-routing/runtime/runtime.log
/data/nemesis/logs/carplay.ev-routing/runtime/runtime.log.1
```

These can be pulled with adb or exported with NEMESIS Manager's copy-logs function. Prefer HMG-API's problem report when it is available because it gathers the relevant HMG-API state, filters unrelated applications and scrubs common identifiers.

The optional legacy NEMESIS wrapper has separate install/recovery diagnostics. It may write `NEMESIS-report-carplay.ev-routing/` to USB and can include OEM APK, ODEX or library inputs. Treat those files as private and share them only intentionally. Native HMG-API installation does not create that legacy report. Nothing is uploaded automatically.
