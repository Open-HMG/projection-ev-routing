# EV routing for phone projection (HMG-API): Android Auto and CarPlay

EV routing from the car's live battery data in the phone's own maps, on Hyundai, Kia and
Genesis Gen5W head units with [HMG-API](https://github.com/Open-HMG/HMG-API).

One mod from two projects: **Android Auto**, willemcvu's
[egmp-aa-ev-feat](https://github.com/willemcvu/egmp-aa-ev-feat) ported to HMG-API by
AwsomeFox; and **CarPlay**, [Isaac Wisdom](https://github.com/isaacwisdom)'s
[E-GMP CarPlay EV Routing](https://github.com/isaacwisdom/egmp-carplay-ev-routing), now the
mod's CarPlay half ([`carplay/`](carplay/README.md)).

| | Android Auto (Google Maps) | CarPlay (Apple Maps) |
|---|---|---|
| Where | this folder (`hmgapi-mod/`, `gpm-ev/`, `tools/`, `docs/`) | [`carplay/`](carplay/README.md) |
| Mod id | `egmp-aa-ev`, `egmp-aa-ev-standalone` | `egmp-aa-ev` from 0.9.0 (was `egmp-carplay-ev-routing`) |
| From | [egmp-aa-ev-hmg-api](https://github.com/Open-HMG/projection-ev-routing) (AwsomeFox), a fork of [egmp-aa-ev-feat](https://github.com/willemcvu/egmp-aa-ev-feat) (willemcvu) | [egmp-carplay-ev-routing](https://github.com/isaacwisdom/egmp-carplay-ev-routing) (Isaac Wisdom) |
| Battery % on arrival, charging stops | ✅ | ✅ |
| Battery preconditioning on the way to a fast charger | ✅ | built, **off by default**: no iPhone has been seen sending these cars the charger yet ([car test](docs/CAR-TEST-0.9.md)) |
| Licence | AGPL-3.0 | GPL-3.0-or-later |

> **Status: one mod, in progress ([#42](https://github.com/Open-HMG/projection-ev-routing/issues/42)).**
> From 0.9.0, `egmp-aa-ev` carries the CarPlay half too (one `mod.json`, one settings page),
> and the CarPlay half plans with what the Android Auto half learns about the car
> ([Roadmap for the combined mod](#roadmap-for-the-combined-mod)). It replaces
> `egmp-carplay-ev-routing` and `egmp-aa-ev-standalone`: on HMG-API 2.0 the catalogue offers
> it to those mods' owners and swaps them, their settings carried over (the CarPlay
> mod's author has signed that over: `hmgapi-mod/key-handover.json`). Installed by hand from
> USB, remove the old mod first (they never run together). `carplay/` still builds the CarPlay
> mod alone, too.

The rest of this page is the Android Auto mod's; the CarPlay mod's own page is
[carplay/README.md](carplay/README.md).

## Android Auto: egmp-aa-ev

Real EV routing in Google Maps on Android Auto for E-GMP cars with Gen5W head units (Hyundai Ioniq 5 and Ioniq 6, Kia EV6): battery % on arrival, charging stops, realistic charge times, and automatic battery preconditioning on the way to a fast charger.

This fork runs it as a mod for [HMG-API](https://github.com/VysseCodes/HMG-API), the successor of the archived HMG Leafia Plus: nothing on the head unit is changed, and firmware support comes from HMG-API's per-car hook maps. The original NEMESIS + Leafia package is still here ([below](#legacy-nemesis--leafia-package)).

> [!WARNING]
> **0.9.0 is a beta.** A test build of it has run on one car (a US Ioniq 5, 260903, Android Auto); Apple Maps' EV routing from the combined mod hasn't been seen on an iPhone yet, and the newest changes are checked off the car only. It changes how the car's Android Auto app behaves while it runs and can ask the car to condition the battery; you use it at your own risk. Not affiliated with Hyundai, Kia or Google.

## Requirements

- An EV HMG-API has a hook map for, any region and software. Made for E-GMP: Hyundai Ioniq 5 (NEEV, NEEV23, NEEV23SE), Kia EV6 (CVEV) and Hyundai Ioniq 6 (CEEV). It also installs on Hyundai's and Kia's other EVs (Kona Electric `OSEV`, Niro EV `DE20EV` `DE22EV` `DEEVPBV` `SG2EV` `SG225EV`, Soul EV `SK3EV` `SK3EV21` `SK3EV22`, Ioniq Electric `AEPEEV`, Creta Electric India `SU2IEV`, and on the builds HMG-API 2.0 maps them on, Kona Electric `OSPEEV` `OSPEEV23` and Soul EV `SK3EVPE` (USA, Canada 260903; Kona Electric Brazil 260415), Inster and Casper Electric `AX1EV` `AX1EVKEV` (Korea 260902, Japan 260729), Porter II Electric `HREV22` `HREV24` `HREV26`, Bongo III EV `PUEV22` `PUEV24` `PUEV26` and Ray EV `TAMEV` (Korea 260902), none of these tried on a car yet), which **start from E-GMP values and need time to learn the car** (see [Other EVs](#limits)). Hybrids, plug-in hybrids and gas cars aren't offered it. Which builds HMG-API maps: its supported cars list; another build: HMG-API's "Map this car from its files", then **Install anyway…**
- [HMG-API](https://github.com/Open-HMG/HMG-API/releases): 2.0.0-beta.1 or newer for `egmp-aa-ev`, 1.1.0 or newer for `egmp-aa-ev-standalone` (1.0.x reads the car too slowly for preconditioning: update HMG-API first)
- Preconditioning needs Maps' route data, which an Android Auto library patch hands over. Two builds, one or the other (each refuses the other):
  - **`egmp-aa-ev`**: HMG-API 2.0 or newer. For Apple Maps' EV routing (CarPlay, wired or wireless) something must tell the iPhone the car is an EV: **Wireless CarPlay + Android Auto** 2.2 or 3.0.0-beta.2 has that built in (leave its **Shared CarPlay identity** setting on; it needs a head unit with a Wi-Fi chip), and **CarPlay Identity** (`carplay-identity`, not released yet) will do it alone, with no Wi-Fi chip. Both are optional requirements: without them, on a car with no Wi-Fi chip or an Android phone, Android Auto EV routing runs and the CarPlay half stays off. Why 2.0: HMG-API before 2.0 reads an optional requirement as a plain one, and CarPlay Identity and Wireless 2.x conflict (on 1.x, use the standalone build). The route data comes from the Wireless mod's turn-by-turn library patch (2.x), from Phone Turn-by-Turn (`projection-tbt`, which has it from Wireless 3.0 on), or else from this build's own copy of that patch, on the library builds listed for the standalone build below.
  - **`egmp-aa-ev-standalone`**: for HMG-API 1.x (1.1.0 or newer), where the full build doesn't install (on 2.0 use the full build: it needs no Wireless mod either, and takes this one's place). Without the Wireless mod: wired Android Auto, or the car's own wireless Android Auto. It carries the Wireless mod's route data patch itself ([credits](#credits)), on the library builds that patch exists for: US 260507 (Ioniq 5, EV6, Ioniq 6), the Canadian Ioniq 5's 260206, and the Ioniq 6's (US 260903, Canada). On another build everything but preconditioning runs. It stays off while a Wireless mod before 3.0 is on (it would take that mod's patch): use `egmp-aa-ev` then. Beside Phone Turn-by-Turn (`projection-tbt`) it runs and leaves the route data patch to that mod ([hmgapi-mod/route/](hmgapi-mod/route/README.md)).
- The energy model needs an Android Auto library build the mod can patch: the two it ships a patch for (`48ee793a`: Ioniq 5 and EV6 US 260507, EV6 Canada 260206; `dbfe7bd2`: Ioniq 6 US 260903 and Canada 260206), or, with an HMG-API newer than 1.1.0-rc.2, any build whose code at the three patch places is the same, which HMG-API finds on the unit (see [Limits](#limits)). Elsewhere preconditioning, live battery data and the EV logs still run

## Features

- **EV routing:** the head unit sends Maps a vehicle energy model with the battery's live energy, so Maps plans stops and shows arrival %.
- **Real capacity:** usable capacity is learned from the BMS, not assumed from the new-car 77.4 kWh.
- **Maps' battery % matches the dash:** the head unit also tells Maps how the car's battery % relates to the battery's energy (Android Auto sensor 26). On E-GMP the two differ, so without it the percentages Maps shows (now, on arrival, at charging stops) read up to 2 points low. US 260507 library build (Ioniq 5 and EV6) for now.
- **Arrival targets (optional):** settings for the battery % Maps plans to arrive with at charging stops and at the destination, sent in the same sensor 26. Off (0) by default, so Maps keeps your own settings.
- **Cold weather:** live outside temperature raises heating and rolling losses in the model.
- **Charge times:** calibrated on real DC sessions and the car's own estimate, including the slow last 10–20 %.
- **Only on an EV it fits:** before anything goes to Maps, the mod checks the car reports a battery state of charge and a pack of 50–90 kWh (its nominal size, or the size its energy and charge imply). Otherwise the energy model and live battery data stay off, and HMG-API's log says why, so a car the model doesn't fit (an EV9's 99.8 kWh pack, a car without a traction battery) never gets a wrong range.
- **EV connectors:** Maps is told the car is electric, with the plugs it takes, for charger filtering: by the car's region (on both phones; CCS1 and J1772 in the USA, Canada and Korea; CCS2 and Type 2 in India, Brazil, Southeast Asia, the Middle East, Australia and Europe; CHAdeMO and Type 1 in Japan), or the pair the owner picks in **Charging plugs**. NACS can be added (**I carry a NACS (Tesla) adapter**).
- **Live battery data for phone apps:** the battery %, the range the cluster shows and the odometer go to the phone as Android Auto's fuel and odometer data, so apps that read the car's data through Android Auto (A Better Route Planner, for one) show the live battery level. No library patch needed, so it works on any Android Auto library build.
- **Preconditioning:** when the next stop is a charger over 50 kW within an hour, the car is asked to warm the battery, through HMG-API's reviewed `conditioning` command. The minimum power, the start window, the arrival distance and the starts per route are settings. One controller, in the mod's relay service, decides for both phones: the first phone that guides keeps the request until its route ends. For Apple Maps it has its own setting, **Off** by default (Watch only, On): it depends on what the iPhone sends, which nobody has seen on these cars yet. Off with the mod's setting or the car's own *battery conditioning* setting. Both builds; the standalone one where it has the route data patch for the car's library build.
- **Learns your car:** steady highway drives (10 km at 60 km/h or more) teach the model this car's real road load, between 0.7× and 1.3× the shipped one. DC fast-charging stops teach it how fast the car really charges in each 10 % SOC band, so Maps' charge times follow the car's own stops. A stop counts only at a charger Google Maps was guiding to (Apple Maps too, while its route is read), where the car charged clearly below the charger's power, so a slow post never makes the car look slow. Both apply from the next Android Auto session. Apple Maps plans with the same learned capacity, charge curve and highway consumption, and the same extra for cold weather (*Apple Maps: use this car's learned consumption*, on by default; not yet compared with a real drive). It works with EV logs off too (it keeps only a few numbers); turning the setting off forgets it.
- **EV logs:** driving and charging, whenever the head unit is on; copied to any USB drive with an `egmp-aa-ev-logs` folder, or (HMG-API build, *EV logs: to a USB drive only*) written straight to that drive with nothing kept on the head unit; share them through an [EV log issue](https://github.com/Open-HMG/projection-ev-routing/issues/new?template=log-submission.yml).
- **Settings** in the HMG-API app: energy model, battery % curve, preconditioning (and its thresholds: chargers faster than 50 kW, start within 60 min, arrived within 200 m, 3 starts per route), live battery data, learning this car's highway consumption, EV logs, EV logs to a USB drive only (off by default), and for CarPlay: EV routing for Apple Maps, the battery capacity, and, both off by default, this car's learned consumption for it and preconditioning for Apple Maps. The rest are on by default; the thresholds apply within about 10 seconds, the rest when Android Auto restarts.

## Install

1. **Remove the NEMESIS versions first:** in NEMESIS Manager (press NAV three times), uninstall `aa.ev.model` and HMG Leafia Plus, then reboot. They replace the Android Auto files HMG-API expects stock, and two energy models would go to Maps.
2. Install [HMG-API](https://github.com/Open-HMG/HMG-API/releases), and for Apple Maps' EV routing its Wireless CarPlay + Android Auto mod (Android Auto needs neither it nor another mod).
3. **Let hooks run:** the EV6 US 260507 and Ioniq 6 US 260903 maps are verified on a car; the others still need the on-car check. In the HMG-API app's **Settings**, tap **Check the map on this car** (hooks run once it passes and the head unit restarts), or turn on **Try unchecked maps** (at the next restart; the boot guard turns hooks off if the unit fails to start three times). No adb needed. Ioniq 6 support requires an HMG-API build that includes the CEEV US 260903 map.
4. Download `egmp-aa-ev-<version>.zip` (on HMG-API 1.x, `egmp-aa-ev-standalone-<version>.zip`) from [Releases](../../releases), put it in a folder `HMGAPI/updates/` on a USB stick, plug it in, and tap **Check the USB stick** in the HMG-API app (on HMG-API 1.x: **Check USB updates**).
5. Preconditioning needs HMG-API's `conditioning` command allowed: on 2.0, **Apply these changes?** lists it with a switch (on to start with; later in **Mods**); 1.x asks on screen the first time.

Updates install the same way. To remove it: HMG-API app → the mod → remove. Details, hook points and logs to check: [hmgapi-mod/README.md](hmgapi-mod/README.md).

### Limits

- **Energy model library builds:** fixed patches for `libautoreceiver_infobank.so` md5 `48ee793a…` (Ioniq 5 and EV6 US 260507, and the EV6 Canada 260206) and `dbfe7bd2…` (Ioniq 6 US 260903 and Canada 260206). The Canadian EV6 and Ioniq 6 builds were identified by [Weab-chan's Canada test fork](https://github.com/Weab-chan/egmp-aa-ev-hmg-api/tree/ioniq-6), whose owner reported the Ioniq 6 working with this patch. For every other build there's one relocatable patch ([`recipes/ev-sensor.sites`](hmgapi-mod/recipes/ev-sensor.sites), HMG-API's `native_sites`): HMG-API after 1.1.0-rc.2 looks for the three places it changes by what the code there looks like (call and branch offsets may differ) and writes nothing unless each is found exactly once. It was made from the US 260507 build and resolves on every Gen5W build of the library in the firmware packages read (10 builds, plus 3 older system images some packages carry), each patch on the same instruction as there; only the US 260507 build has run it on a car. On a car, the mod's log says `ev-sensor-sites … in place`, or why not. It accepts sensor types up to 23, so the battery % curve (26) stays on the fixed-patch builds. On a build it doesn't fit, or an older HMG-API, the model stays off; fuel type, connectors and live battery data still reach Maps, and preconditioning and the logs run. A build can still get a fixed recipe ([`tools/mkrecipe.py`](hmgapi-mod/tools/mkrecipe.py)). Maps' route data (preconditioning) has relocatable recipes too: Phone Turn-by-Turn's `aa-tbt*.sites`, copied into [`hmgapi-mod/route/`](hmgapi-mod/route/README.md), which fit every Gen5W build of the library in the firmware packages read. The mod carries each merged with `ev-sensor.sites` (where both fit) and alone (for a build the energy model's doesn't fit; none among those read), so a car without Phone Turn-by-Turn still gets the route data.
- **Other EVs (not E-GMP):** the Kona Electric, Niro EV, Soul EV and Ioniq Electric get the Ioniq 5's model to start from. The mod's EV check still turns it off on a pack outside 50–90 kWh (the Ioniq Electric's, the 39 kWh Kona's, the Inster and Casper Electric's 42 and 49 kWh, the Ray EV's 35.2 kWh, and the Creta Electric's, which reads as 102.8 kWh until HMG-API's map for it has the CAN database generation point, below): on those cars the mod sends Maps only the fuel type, the plugs and the live battery data. Then it **needs time to learn the car**: its highway consumption from steady drives (10 km at 60 km/h or more; on these cars the shipped values count for less, so it's most of the way after about 200 km) and its usable capacity from a charge above 60 %. Until then Maps' arrival % can be well off. Charge times start from E-GMP's 800 V curve, much faster than a 400 V car charges, so Maps plans stops too short until the car has made a DC stop or two at a charger Maps guided it to; on these cars one stop moves most of the way. AC charge times aren't learned. The plugs sent go by region (see EV connectors). On HMG-API 2.0 these cars take **`egmp-aa-ev`**: the Wireless CarPlay + Android Auto mod (which supports only E-GMP cars, and a few others that aren't EVs) is optional there. On HMG-API 1.1, **`egmp-aa-ev-standalone`** takes the models in its list (by model code, any firmware); the newer builds this release adds by product and firmware need HMG-API 2.0 and `egmp-aa-ev`. Preconditioning stays off on them: it's only for the E-GMP cars, even where Maps' route data reaches the mod, since nobody has checked what a 400 V car's battery conditioning does with these requests. Logs from these cars (see the log issue) would let them get their own values.
- **Cars below CAN database generation 2** (the Creta Electric India is one; E-GMP is 2): the car's own apps read their EV signals by this generation, and so does the mod, from HMG-API's `framework.HevService.canDbGeneration` hook point (HMG-API #525). Below 2 the pack size counts in 1 Wh steps (so a 51.4 kWh Creta isn't taken for 102.8 kWh and turned off; on 2 it's always 2 Wh steps); the range the cluster shows comes from HEV `ADDED_DIST_DATC_OFF` where the navigation battery packet has none; climate on/off comes from the climate control's state, and the live climate power from the car's own consumption screen input (HEV `PWR_E_COMPRESSOR`, less the battery's cooling), since these cars don't send the climate power E-GMP does; highway learning takes that same climate out, and the winter add-on's drain is that climate plus the battery heater, as on E-GMP (on generation 0, the Creta's, the head unit never receives the heater's power, so it's left out). With an HMG-API whose map for the car doesn't have the point yet, the car reads as E-GMP. The car's model values (charge curve, mass, road load) are still E-GMP's, learned as above.
- **Preconditioning and HMG-API 1.0's checks:** HMG-API refuses a start when the car isn't READY, Battery Conditioning is off, or the pack is already warm (21 °C / 70 °F on an Ioniq 5), and stops a request if the car's indicator doesn't come on within 2 minutes (5 on the EV6; from 1.1 on, only once the charger is 18 minutes away or less). After such a timeout, automatic starts wait for a manual one or a new drive. A start refused for anything else is tried again every 5 minutes.
- **EV6 calibration:** the EV6 has its own road load, fitted on a 2022 EV6's logs (0.8.0), with the Ioniq 5's 77.4-kWh pack and 800 V charging model and its usable capacity learned from the BMS.
- **Ioniq 5 calibration:** the Ioniq 5's road load is fitted on a 2023 Ioniq 5's interstate logs (issue #22): 16 % less energy at highway speed than the rolldown values it used before. Those logs were from a single-motor car above 15 °C; AWD and winter logs would refine it.
- **Ioniq 6 calibration:** the Ioniq 6 initially uses the same 77.4-kWh E-GMP battery and charging model as the Ioniq 5. Live BMS energy immediately teaches it the car's usable capacity. Its road load (A 175 N, C 0.30) is an estimate from EPA figures and one owner's road trip, not yet fitted from logs, so it learns from the car's own highway driving faster than the Ioniq 5 and EV6 do. Up to 0.8.2 it used the Ioniq 5 rolldown's, which overestimated highway energy by about a third. Ioniq 6 EV logs are still wanted to fit it.

What HMG-API offers and lacks for EV routing: [docs/HMG-API-COMPARISON.md](docs/HMG-API-COMPARISON.md).

## EV logs

The head unit records a small log whenever the car is on, driving or charging: battery energy and power, speed, temperatures, climate, charging and Maps' route plan. No location, no full VIN, no times of day. It keeps up to 100 MB, oldest first out.

To collect and share them:

1. Make a folder named `egmp-aa-ev-logs` at the top level of any FAT32/exFAT USB drive.
2. With the car on, plug the drive into the USB data port. Within about 20 seconds a pop-up says how many logs were copied ("… Safe to remove"). Turn logging off with the mod's *EV logs* setting.
3. Open an [EV log issue](https://github.com/Open-HMG/projection-ev-routing/issues/new?template=log-submission.yml) and drag the `egmp-*.csv` files from that folder into it. Issues are public.

**Nothing on the head unit (HMG-API build).** The log is small (about 150 KB an hour, 100 MB at most), but if you'd rather not have it written to the head unit's storage at all, turn on *EV logs: to a USB drive only* and leave a drive with the `egmp-aa-ev-logs` folder plugged in. The log is then written straight to the drive, and nothing is logged while no such drive is in. A drive plugged in mid-drive starts logging within a minute. Turn the car off before taking the drive out, or the last minute may be missing. On cars where the phone and the drive share the one USB data port (the 2022 Ioniq 5), this suits wireless Android Auto and CarPlay. Turning *EV logs* off stops the log altogether; the car is still learned if *Learn this car* is on.

Logs from different cars, climates and battery ages are what improve the energy model most. Format details: [LOGGING](docs/LOGGING.md).

## Keeping what the mod has learned

The mod keeps three things it learned about your car: the usable battery capacity, the highway road load, and the DC charge curve. They're a few numbers in the Android Auto app's own storage, next to the EV logs, not in HMG-API's folder. None of the table below has been checked on a car yet: it's from reading the code.

| What you do | Learned values and EV logs on the head unit |
|---|---|
| Update the mod | kept |
| Remove the mod and install it again | kept |
| Uninstall HMG-API, also with *Also delete my mods and settings* | kept |
| Turn *Learn this car* off | the road load and charge curve are deleted, on purpose |
| Clear the Android Auto app's data, or factory reset the head unit | **lost** |
| Update the car's own software | not known: make a backup first |

**Backup.** Plug in a USB drive with the `egmp-aa-ev-logs` folder (the one for the EV logs), with *Learn this car* on. The mod writes `learned-<model>.txt` there, for example `learned-NEEV.txt`, and keeps it up to date whenever that drive is in. It holds the model code and the learned numbers: no VIN, serial number, dates or places. EV logs are copied to the drive but never back to the car.

**Restore.** After the reset, install the mod and plug the same drive in **before driving**. Leave it in until a pop-up says something was restored, usually within two minutes. Android Auto uses it from its next connection.

- Only what the car hasn't learned yet is restored, each of the three on its own, and only from a backup of the same model. The capacity is usually learned again within seconds, so the car then keeps its own. After one 10 km highway stretch or one DC stop, the car keeps its own road load or charge curve too.
- A damaged file, or one with a number out of range, isn't restored at all.
- If you turned *Learn this car* off and it deleted something, that car doesn't restore a backup when you turn it on again. Only clearing the Android Auto app's data or a factory reset lifts that.
- When the car has learned less than the backup on the drive, the drive's older file is kept as `learned-<model>-previous.txt` (one such file, the one learned from the most). The mod never reads that one. To use it after another reset, rename it to `learned-<model>.txt` first.
- With two drives in, the backup learned from more is restored.
- Two cars of the same model need a drive each: the file can't tell them apart.

## Docs

| | |
|---|---|
| [ENERGY-MODEL](docs/ENERGY-MODEL.md) | the energy model and its calibration |
| [PRECONDITIONING](docs/PRECONDITIONING.md) | how preconditioning works |
| [LOGGING](docs/LOGGING.md) | EV log format and `tools/evlog.py` |
| [DATA-SOURCES](docs/DATA-SOURCES.md) | vehicle data the head unit exposes |
| [RESEARCH](docs/RESEARCH.md) | head unit internals and the patch design |
| [AA-INTEGRATION](docs/AA-INTEGRATION.md) | newer Android Auto / CarPlay features for EV routing and turn-by-turn, ranked (2026-11) |
| [HANDOFF](docs/HANDOFF.md) | developer guide for the NEMESIS package: build, install, troubleshooting |
| [CAR-TEST-0.9](docs/CAR-TEST-0.9.md) | what to check in the car before 0.9.0, step by step |
| [ROADMAP](docs/ROADMAP.md) | what's next |
| [HMG-API-COMPARISON](docs/HMG-API-COMPARISON.md) | the HMG-API mod against HMG-API's built-ins: data, features, gaps |

## Building and releasing

The HMG-API mod builds from this repo with the [HMG-API mod SDK](https://github.com/Open-HMG/HMG-API/blob/main/tools/sdk/README.txt) that [`hmgapi-sdk.json`](hmgapi-sdk.json) pins (a release and its SHA-256, the pin HMG-API's reusable mod workflow uses). [`hmgapi-mod/sdk.sh`](hmgapi-mod/sdk.sh) fetches and checks it, with HMG-API's hook maps for the tests, into `.hmgapi/`. The tests also want the [Wireless CarPlay + Android Auto](https://github.com/Open-HMG/hmgapi-wireless-cp-aa) mod's repo next to this one. No car files:

```sh
sh hmgapi-mod/build.sh                                         # build/mod/egmp-aa-ev{,-standalone}/
WIRELESS=../hmgapi-wireless-cp-aa/wireless-carplay-aa \
  sh hmgapi-mod/test/run.sh                                     # every off-car test, both builds
sh hmgapi-mod/build.sh ~/hmg-keys/<key>                        # + dist/<id>-<version>.zip, signed
```

Both builds come from the same sources: [`hmgapi-mod/variants.py`](hmgapi-mod/variants.py) makes the standalone one's `mod.json` and `settings.json` (no `requires`, and no CarPlay half or its settings). To move to a newer HMG-API, change `hmgapi-sdk.json` (and `WIRELESS_REF` in both workflows); CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) builds and tests every push and pull request.

**Releases** are built by CI ([`.github/workflows/release.yml`](.github/workflows/release.yml)): set `"version"` in `hmgapi-mod/mod.json`, merge, then create a release in GitHub's UI with the tag `v<version>`. CI checks the tag matches, runs the tests, builds both mods signed with the `HMGAPI_AUTHOR_KEY` secret (your HMG-API author key file's contents) and attaches each one's zip to the release. 0.8.4 is the last version with NEMESIS packages: HMG-API 2.0 installs mods itself, not through NEMESIS. More: [hmgapi-mod/README.md](hmgapi-mod/README.md#releasing).

**The CarPlay mod** (`carplay/`) builds with its own tools ([carplay/docs/BUILDING.md](carplay/docs/BUILDING.md)). CI builds and tests it against the HMG-API source of the release `hmgapi-sdk.json` pins, and the same Wireless mod, signed with a throwaway key: [`tools/carplay-ci.sh`](tools/carplay-ci.sh) (its top lists the inputs; the same command runs locally). Its releases are signed with its own author key (`carplay/release.json` `author_uuid`), so they're built by whoever holds that key, not by `release.yml`.

## Legacy: NEMESIS + Leafia package

The original package (`gpm-ev/`, `packages/`, `release/`), for a head unit with NEMESIS and **HMG Leafia Plus v1.0.5** on US 260507 (`NEEV.USA.0000.V015.012.260507`). It modifies the Android Auto app's files: the installer checks every file first and keeps a byte-for-byte backup.

1. Download the `-usb.zip` from [Releases](../../releases) and copy its **contents** to an empty FAT32/exFAT drive.
2. Car on, plug the drive into a USB data port, tap **Yes** when NEMESIS asks. The head unit restarts when it's done.

To uninstall: NEMESIS Manager → `aa.ev.model` → uninstall, then reboot; Leafia's files are restored exactly. More in the release's [README.txt](release/README.txt). The release contains no Hyundai or Google files, only small binary deltas that [`lpatch`](third_party/lpatch) applies to your unit's own files.

Building it patches files from your own head unit (not in this repo); see [HANDOFF](docs/HANDOFF.md) for what goes in `private/` and the toolchain.

```sh
PY=/path/to/python sh tools/build_all.sh   # build everything
sh gpm-ev/test/run.sh                      # Java host tests
bash tools/test_package.sh                 # package install/uninstall sandbox
sh tools/test_evlog.sh                     # EV log tools
sh tools/build_release.sh v0.2.0           # USB release zip
```

## Roadmap for the combined mod

[#42](https://github.com/Open-HMG/projection-ev-routing/issues/42) tracks it. Done, off the car only:

- **One mod for both phones** (0.9.0). `egmp-aa-ev`'s entry (`HmgApiEntry`) hands GPM to the
  Android Auto half and the iAP2 service (`com.tcc.iap2server`) to the CarPlay half
  (`carplay/src/java`, `EvRouting`), each failing alone. One settings page: the CarPlay
  half's `carplay_ev` (on) and its `battery_capacity_wh_override`, the CarPlay mod's own key.
  Its bridge and profiles go on by model (`parts`, `patches.json`), only with `carplay_ev` on.
  The standalone build stays Android Auto only (the CarPlay half needs a CarPlay identification
  API, from CarPlay Identity or the Wireless mod 2.2 or a 3.0 beta, which only a mod that requires one can use). The full build's
  requirements are optional (HMG-API 2.0): without either
  (`HmgApiEntry.identityHere`) the CarPlay half stays off and says so, and the Android Auto
  half runs alone. The CarPlay half asks `carplay-identity` first, then `wireless-carplay-aa`
  (`EvRouting.IDENTITY_PROVIDERS`); both publish the same `CarPlayIdentification`. The iAP2 hook
  points aren't declared in `mod.json`: HMG-API turns all of a mod's hooks off where one
  declared point is missing, and the Korean EV6's map lacks `iap2.service.on_destroy`; the
  CarPlay half checks them itself.
- **One source of car data.** The relay service keeps what the Android Auto half learns
  (capacity, road load scale, DC charge curve, highway consumption and the cold's extra) for
  both halves' processes, so an iPhone plans with what was learned with either phone. The CarPlay half's charging contract is the DC curve Google Maps gets,
  at the learned capacity; its current energy is the BMS available energy; its altitude
  figures come from the model's mass and drivetrain loss, its consumption figures move with the
  car's learned ones, and its plugs are the ones Google Maps gets ([carplay/docs/CONTRACTS.md](carplay/docs/CONTRACTS.md)).
- **One preconditioning controller.** The phones' halves only report their route; the relay
  service decides and asks HMG-API ([docs/PRECONDITIONING.md](docs/PRECONDITIONING.md#in-the-hmg-api-mod)).
  A crash or an unplugged phone ends the request. Apple Maps' next stop is read by changing two
  pointers in the CarPlay service's memory, only with its setting on Watch only or On
  ([what that means for other mods](docs/HMG-API-COMPARISON.md#37-what-hmg-api-cant-see)).

Still open: the [car test](docs/CAR-TEST-0.9.md), which decides whether preconditioning for
Apple Maps ships on; which speeds Apple's ten consumption figures stand for (taken from
xwtk's reading, not confirmed); and what [the roadmap](docs/ROADMAP.md) lists for later.
- **The CarPlay identity after Wireless 3.0's betas.** 2.2 and 3.0.0-beta.2 have the shared
  CarPlay identity built in, and this mod uses it there. It is planned to move into its own mod,
  CarPlay Identity (`carplay-identity`), as turn-by-turn moved to Phone Turn-by-Turn: it
  patches `libiap2session.so`, so it stays a mod rather than part of HMG-API, and it needs no
  Wi-Fi chip. That mod isn't released yet; this one already asks for it first.

Settled: Maps' route data no longer depends on the Wireless mod. The full build takes it from
Wireless 2.x or Phone Turn-by-Turn where one is on, else from its own copy of the patch.

## Hook points and readings this mod is waiting for

Until HMG-API has these, the Android Auto half reaches the same things by method name or
with its own library patch:

| For | What | Where it stands |
|---|---|---|
| Climate state for the energy model; the sensor source's teardown and raw send | `framework.datc_service.is_unit_celsius`, `framework.datc_service.vr_climate_status`, `gpm.sensor_source.report_diagnostics`, `gpm.sensor_source.shutdown` | [HMG-API #214](https://github.com/Open-HMG/HMG-API/pull/214). HMG-API 2.0 has the teardown (`androidauto.SensorSource.shutdown`, on all but the Korean EV6's map); this mod still finds it by name, because the standalone build also runs on 1.x |
| Usable energy, range, charge limits, aux power and drive mode as HMG-API readings | readings | [HMG-API #212](https://github.com/Open-HMG/HMG-API/pull/212), open |
| Raw Android Auto sends and a navigation listener from HMG-API itself | API | [HMG-API #221](https://github.com/Open-HMG/HMG-API/pull/221), open |

## Credits

**Android Auto half:** [willemcvu](https://github.com/willemcvu) wrote
[egmp-aa-ev-feat](https://github.com/willemcvu/egmp-aa-ev-feat): the energy model, battery
preconditioning and EV logging this is built on. [AwsomeFox](https://github.com/AwsomeFox)
ported it to HMG-API and added the per-car calibration, the learning and the battery %
curve. Car logs and test builds: **biscober** (EV6 calibration, issue #13), **Weab-chan**
(Canadian Ioniq 6 and EV6 test build and its fixes, #23, and the Ioniq 6 route data patch),
the Ioniq 5 owner in issue #22, **Alex Kozler**, **lemoyneiv** and
**crashahotrod** (pull requests).

**CarPlay half:** [Isaac Wisdom](https://github.com/isaacwisdom) wrote
[egmp-carplay-ev-routing](https://github.com/isaacwisdom/egmp-carplay-ev-routing). Its
charging and consumption dictionaries come from [augard/evmaps](https://github.com/augard/evmaps);
its own credits are in [carplay/NOTICE.md](carplay/NOTICE.md). Which charging fields an iPhone's
route guidance has, and how to ask for them, is known from the documentation of
[projection.ev-routing](https://github.com/xwtk/projection.ev-routing) (xwtk and others) and
[mib2q-carplay](https://github.com/luka-dev/mib2q-carplay-rgi) (luka-dev); no code of theirs is used.

**Both:** [HMG-API](https://github.com/VysseCodes/HMG-API) (VysseCodes), [NEMESIS](https://github.com/xwtk/hmg_nemesis) (xwtk), [HMG Leafia Plus](https://github.com/VysseCodes/HMG-Leafia-Plus) (including `lpatch`, GPL-3.0), [aa-proxy-rs](https://github.com/aa-proxy/aa-proxy-rs), [open-android-auto](https://github.com/mrmees/open-android-auto), [gen5w-preconditioning](https://github.com/paytondevs/gen5w-preconditioning).

The standalone build's route data patch is the turn-by-turn library recipes of the [Wireless CarPlay + Android Auto](https://github.com/Open-HMG/hmgapi-wireless-cp-aa) mod and [Phone Turn-by-Turn](https://github.com/Open-HMG/projection-tbt), copied unchanged ([hmgapi-mod/route/](hmgapi-mod/route/README.md)): US 260507 and the Canadian Ioniq 5 by **VysseCodes** (from NEMESIS's `projection.tbt` package), the Ioniq 6 by **Weab-chan**. Weab-chan's Canadian Ioniq 6 and EV6 test build also found the Android Auto shutdown crash and the other fixes in [#23](https://github.com/Open-HMG/projection-ev-routing/pull/23).

## License

The Android Auto half and everything outside `carplay/` is [AGPL-3.0](LICENSE), the same as HMG-API. `carplay/` stays GPL-3.0-or-later ([carplay/LICENSE](carplay/LICENSE)); the two can be combined in one work (GPLv3 section 13), each part under its own licence. The combined mod says so for now (`"license": "AGPL-3.0 AND GPL-3.0-or-later"`, both licence texts in the package); one licence for the whole is the owners' decision. `third_party/lpatch` stays GPL-3.0 (its own [LICENSE](third_party/lpatch/LICENSE)), which the AGPL allows combining with.
