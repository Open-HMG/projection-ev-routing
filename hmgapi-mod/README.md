# egmp-aa-ev as an HMG-API mod

The same EV routing as the NEMESIS package (energy model for Google Maps, automatic
battery preconditioning on the way to a DC charger, EV logs), as a mod for
[HMG-API](https://github.com/VysseCodes/HMG-API), the replacement for HMG Leafia Plus.
Nothing in the head unit's files is changed: HMG-API hooks the Android Auto app (GPM)
while it runs and patches its library in memory.

> [!WARNING]
> **0.9.0 is a beta.** A test build of it has run on one car (a US Ioniq 5, 260903, Android
> Auto); the CarPlay half hasn't been seen reaching an iPhone yet, and the newest changes are
> checked off the car only (`test/run.sh`). Read [docs/HMG-API-COMPARISON.md](../docs/HMG-API-COMPARISON.md)
> for what's known and what isn't.

## How it maps onto HMG-API

| Part | What it is |
|---|---|
| `mod.json` | id `egmp-aa-ev`; every EV model HMG-API can map, any region and firmware: the E-GMP cars it's made for, Ioniq 5 (NEEV, NEEV23, NEEV23SE), EV6 (CVEV), Ioniq 6 (CEEV), and the other EVs, which start from E-GMP values (Kona Electric, Niro EV, Soul EV, Ioniq Electric, Creta Electric India, and by product and firmware as HMG-API's maps list them, Inster and Casper Electric, Porter II Electric, Bongo III EV, Ray EV; `HmgApiEntry.egmp` tells them apart, and `RoadLearn` learns them faster; preconditioning only on E-GMP; which signals a car sends is by its CAN database generation, `CanDb`, from HMG-API's `framework.HevService.canDbGeneration` where its map has it). Hooks run where HMG-API has a map, the energy model where a recipe matches the library and the EV check passes; hook points, library recipes, Android Auto fuel/connector types (the plugs by region or the `ev_connectors` setting, `HmgApiEntry.connectors`), the `conditioning` command, the USB folder, two services |
| `hooks.jar` (`src/`) | in GPM: `HmgApiEntry` (the hooks), `EvModelSender`, `Precond` and `AaFeed` (Maps' route to the relay, and its answer), `EvCar` over `HmgCar` (the car's services by name through HMG-API's hook map), `NativeCheck`, `Relay`; plus NavProto, PrecondCore, EvRowAgg, EvLogger, EvModelTemplate and EvDriveLog shared with the NEMESIS build (`gpm-ev/src`) |
| `recipes/*.recipe` | egmp's three Android Auto library patches as HMG-API memory recipes, one per library build (`tools/mkrecipe.py`; `48ee793a`: Ioniq 5 and EV6 US 260507, EV6 Canada 260206; `dbfe7bd2`: Ioniq 6 US 260903 and Canada 260206), each clear of the matching Wireless mod turn-by-turn recipe. Both take sensor types up to 26 (the battery % curve and arrival targets); `48ee793a` also widens `EvConnectorType_IsValid` to 0–14, so the `ev_connector_nacs` setting can add NACS (14) to the connectors. The `dbfe7bd2` window for type 26 was checked against the US build's identical bytes, not the Ioniq 6 file. `NativeCheck` reads them itself, so another build is one more recipe here and in `mod.json`. `recipes/ev-sensor.sites`: the same patches as one relocatable recipe (`native_sites`, HMG-API after 1.1.0-rc.2), for any other build with the same code there (every Gen5W build of the library in the firmware packages read); `NativeCheck` reads back what HMG-API resolved for this library (`/data/hmgapi/public/sites/<mod>/`), and `test/sites-test.sh` resolves it with HMG-API's `SiteFind` on a stock library |
| `route/` | Maps' route data: the turn-by-turn library recipes of projection-tbt (and the Wireless mod 2.x), fixed and relocatable (`aa-tbt*.sites`), copied unchanged and credited in `route/README.md`. `variants.py` merges each with the energy model's recipe for the same build (`ev-sensor-route-*`), since HMG-API applies one recipe per library for a mod, and adds each alone (`route-*`) for builds without an energy model recipe that fits |
| `relay.jar` (`service/`) | service `relay` (user `system`): decides about preconditioning for both phones (`PrecondLoop`, `PrecondHub`, `PrecondCore`) from the routes they report (`facts`), and asks for it with HMG-API's `conditioning` command, which HMG-API answers only for a mod's own service ([PRECONDITIONING](../docs/PRECONDITIONING.md#in-the-hmg-api-mod)); keeps what GPM learns (capacity, road scale, DC curve, highway consumption and the cold) for the mod's other processes (`get`/`put`; the CarPlay half may only read those) |
| CarPlay half (full build) | `carplay/src/java` in `hooks.jar`: `HmgApiEntry` hands `com.tcc.iap2server` to `org.egmp.carplay.ev.EvRouting` (with `carplay_ev` on). `files/libcarplayev.so` (its JNI bridge, built here with clang and ld.lld), `profiles/` and `patches.json`, put on the unit by model (`parts`). `"replaces"` (and `"conflicts"`) `egmp-carplay-ev-routing <1.0.0`, and `egmp-aa-ev-standalone <1.0.0`: HMG-API 2.0's catalogue swaps them for this mod. Its charging contract comes from the relay's `dc_curve` and `capacity_wh` ([carplay/docs/CONTRACTS.md](../carplay/docs/CONTRACTS.md)) |
| `shared/src` | for the relay service: the line the phones' halves send it (`PrecondFacts`, in both jars), whose route counts (`PrecondHub`) and which cars may precondition (`PrecondCars`) |
| `scripts/offload.sh` | service `offload` (root): copies EV logs to a USB drive with an `egmp-aa-ev-logs` folder, and carries the learned values' backup to it and back (`LearnedBackup.java` makes and checks it; [LOGGING](../docs/LOGGING.md#learned-values-backup)) |
| `settings.json` | `energy_model`, `battery_curve`, `preconditioning`, `live_data`, `model_learning`, `ev_log` (all on), `ev_log_usb_only` (off: the EV log goes straight to a USB drive through the `offload` service, nothing to the head unit); Maps' arrival targets `arrival_charger_pct` and `arrival_dest_pct` (0: Maps' own; sent in sensor 26, applied at once while it is on); and the preconditioning thresholds `precond_min_kw` (50), `precond_window_min` (60), `precond_arrival_m` (200), `precond_max_starts` (3): `PrecondCore.Config`, applied within about 10 seconds. In the full build also the CarPlay half's `carplay_ev` (on), `precond_carplay` (`off`, `watch`, `on`; off), `carplay_learned_consumption` (off) and `battery_capacity_wh_override` (`auto`) |

Hook points used (all in HMG-API 1.0.0, mapped on every HMG-API map: Ioniq 5 and EV6 in the US and Canada, Ioniq 5 US 260903, and the Ioniq 6 US 260903 map):
`gpm.sensor_source.init` (change: sensor 23 when the library patch is in place, sensor
26 (the battery % curve, `SocCurve`) where that build's recipe lets the library take it, and
the fuel (6) and odometer (5) sensors for the live battery data, both only when the EV
check passes: a battery state of charge, and a 50-90 kWh pack by its nominal size or
energy / SOC (`EvCar.notAnEvWeFit`); start the senders and
preconditioning), `gpm.receiver.destroy` and
`gpm.receiver_service.disconnected` (stop them), `gpm.navigation_status.next_turn`
(Maps' route messages, event 33), `gpm.navigation_status.status` (guidance state).

Readings used by the relay service, all in HMG-API 1.0.0 (`vehicle.read`): `hv.ready`,
`hv.conditioning` and `hv.conditioning_active`.

## Build

Needs a JDK, the Android SDK (build-tools and a platform `android.jar`; `ANDROID_HOME`)
and the HMG-API mod SDK `hmgapi-sdk.json` pins (`sh hmgapi-mod/sdk.sh` fetches it, with HMG-API's
hook maps for the tests; or set `HMGAPI_SDK` and `HMGAPI_MAPS`), and for the CarPlay half the
Wireless mod's source (2.2.0-rc.4 or newer: its CarPlay identification API; `WIRELESS`) and
clang with ld.lld (`CLANG`, `LLD`: the JNI bridge, for ARM). No car files.

```bash
WIRELESS=../hmgapi-wireless-cp-aa/wireless-carplay-aa sh hmgapi-mod/build.sh
```

```bash
WIRELESS=../hmgapi-wireless-cp-aa/wireless-carplay-aa sh hmgapi-mod/test/run.sh
```

The first gives `build/mod/egmp-aa-ev/` and `build/mod/egmp-aa-ev-standalone/` (for HMG-API 1.x: no
Wireless mod, no CarPlay classes; its library recipes carry the Wireless mod's route data patch, `route/`, merged with ours:
[`variants.py`](variants.py)). With your HMG-API author key it also signs the
packages, `dist/<id>-<version>.zip`. Make a key once, keep it private and backed up
(a lost key means owners must remove the mod before installing a new one):

```bash
java -cp "$HMGAPI_SDK/lib/hmgapi-engine.jar" hmgapi.engine.Signing keygen ~/hmg-keys/egmp.key
```

```bash
sh hmgapi-mod/build.sh ~/hmg-keys/egmp.key
```

## Install (on a car with HMG-API)

1. **Remove the NEMESIS build first** (NEMESIS Manager → `aa.ev.model` → uninstall,
   reboot), and HMG Leafia Plus: both replace the files HMG-API hooks, and two energy
   models would go to Maps.
2. HMG-API 2.0 or newer (the standalone build: 1.1.0 or newer, for the models in its list;
   the newer builds, matched by product and firmware, take the full build on 2.0). For CarPlay EV routing,
   the **Wireless CarPlay + Android Auto** mod 2.2 or 3.0.0-beta.2, with its **Shared CarPlay
   identity** setting on (it needs a Wi-Fi chip), or **CarPlay Identity** (`carplay-identity`,
   which needs none) once it's released. Android Auto EV routing needs neither (the route data comes from
   Wireless 2.x, Phone Turn-by-Turn, or this mod's own library patch).
3. Hook map: the EV6 US 260507 and Ioniq 6 US 260903 maps are verified; the others
   still need the on-car check. In the HMG-API app's **Settings**, tap **Check the map on this car**
   (hooks run once it passes and the head unit restarts), or turn on **Try unchecked
   maps** (at the next restart; the boot guard turns hooks off if the unit fails to
   start three times). Making a Car Report runs the same check. Ioniq 6 support needs
   an HMG-API build containing the CEEV US 260903 map. No adb needed.
4. Download `egmp-aa-ev-<version>.zip` from the repo's Releases (or build it, above), put
   it in `HMGAPI/updates/` on a USB stick, then **Check the USB stick** in the HMG-API app
   (on HMG-API 1.x: **Check USB updates**), or install it over adb. Until the author key is on HMG-API's trusted list
   (`maps/authors.json`), HMG-API installs it with a warning.
5. Preconditioning needs `conditioning` allowed for this mod: HMG-API 2.0 lists it with a
   switch in **Apply these changes?** (on to start with; later in **Mods**), 1.x asks on
   screen the first time.

What to look at on the car: HMG-API's log for `[egmp-aa-ev]` lines (the native patch
"applied", "EV routing hooks in ..."), logcat tags `EvModelSender` ("energy model sent")
and `EvPrecond`, and `hmgapid service-log egmp-aa-ev relay` (every preconditioning decision, with
`[aa]` or `[cp]` in front). What to try, step by step: [CAR-TEST-0.9](../docs/CAR-TEST-0.9.md). "energy model off: the Android Auto
library patch isn't in place" means neither a fixed recipe (`48ee793a`: Ioniq 5 and EV6
US 260507, EV6 Canada 260206; `dbfe7bd2`: Ioniq 6 US 260903 and Canada 260206) nor the relocatable one fits this car's library; the reason
after it says which (for `recipes/ev-sensor.sites`: not resolved yet, or which site
HMG-API didn't find). "energy model and live battery data off on this car: ..." is the EV
check, with the reason. "not an E-GMP car (...)" means another EV, starting from E-GMP
values and learning; it names the car's CAN database generation ("not known (read as
E-GMP)" while HMG-API's map for the car doesn't have the point, or the HEV service hasn't
answered yet; "older signals" below 2).

## Releasing

Releases are built by CI, from a release created in GitHub's UI
(`.github/workflows/release.yml`):

1. Set `"version"` in `hmgapi-mod/mod.json` (e.g. `0.3.1`) and merge it to `main`.
2. In GitHub: **Releases → Draft a new release**, tag `v0.3.1` (the same version), publish.
3. CI checks the tag matches `mod.json`, checks out HMG-API (`HMGAPI_REF` in the
   workflow, a release tag), runs `test/run.sh`, builds the mod signed with your author
   key and attaches `egmp-aa-ev-0.3.1.zip` and `egmp-aa-ev-standalone-0.3.1.zip` to the
   release (no NEMESIS packages since 0.9.0). A failed check leaves the release without
   them; fix it and re-run the workflow.

Repository secret it needs (Settings → Secrets and variables → Actions):

| Secret | What |
|---|---|
| `HMGAPI_AUTHOR_KEY` | the contents of your HMG-API author key file (`Signing keygen`, one line; CI derives the `.pub` from it). Every version must be signed with the same key: HMG-API only updates a mod from the key that installed it. Keep the file backed up outside GitHub too. |

The mod's id comes with a UUID made from that key (`java -cp ../HMG-API/out/engine-host
hmgapi.engine.Signing uuid <key file>`); to have HMG-API list it as a trusted author,
open an issue on HMG-API with the UUID and where the mod is published.
