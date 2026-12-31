# Charging and consumption contracts

Special credit to [augard/evmaps](https://github.com/augard/evmaps): its Porsche implementation supplied the parameter dictionaries and reference material behind these contracts. Our iAP2 model pairing was verified separately; the Porsche app's model IDs are different.

Each vehicle profile contains two objects with `model_id` and `vehicle_parameters`. They are sent as compact UTF-8 JSON strings with a trailing NUL in every VehicleStatus update. The whole profile and its metadata are not sent as contract JSON.

| Profile key | Decimal model_id | Hex reference | A101 parameter |
|---|---:|---|---:|
| charging_contract | 12582922 | 0x00C0000A | 26 |
| consumption_contract | 12582921 | 0x00C00009 | 27 |

IDs are JSON integers shared across profiles, not vehicle identifiers. Preserve their roles, field spelling and types. This reference describes our implementation rather than an official Apple specification.

## Charging

| vehicle_parameters field | Shape / units | Meaning |
|---|---|---|
| vehicle_energy_axis_wh | 11 numbers, Wh | Increasing battery-energy breakpoints. |
| vehicle_charge_axis_w | 11 numbers, W | Charging power at the corresponding energy point. |
| energy_w_per_h | 21 numbers | Physical meaning and interpolation are unresolved. A Taycan's (see below). |
| efficiency_factor | Number, dimensionless | 0.95 in the profiles; precise application is unresolved. |

Energy and charging-power arrays pair by index. The reference energy axis spans 0–77400 Wh. The checked-in capacity variants pre-scale `vehicle_energy_axis_wh` and the separate 21-entry `energy_w_per_h` sequence; charging power is unchanged. Runtime selects one prepared variant by the BMS nominal capacity; only for a capacity without one does it scale the nearest, by the same rule. The precise meaning of `energy_w_per_h` remains unresolved, so this capacity-relative treatment is experimental.

The bundled Ioniq 5 charging object:

```json
{
  "model_id": 12582922,
  "vehicle_parameters": {
    "vehicle_energy_axis_wh": [0, 20000, 38700, 41022, 61920, 62694, 65790, 69660, 73530, 75852, 77400],
    "vehicle_charge_axis_w": [230000, 235000, 228000, 160000, 160000, 70000, 48500, 33500, 25500, 17000, 12000],
    "energy_w_per_h": [0, 3650, 7350, 11300, 15100, 18700, 22600, 26350, 30150, 34050, 37850, 41600, 45400, 49400, 53050, 57150, 60950, 64950, 68750, 72750, 77050],
    "efficiency_factor": 0.95
  }
}
```

## Consumption

| vehicle_parameters field | Shape / units | Meaning |
|---|---|---|
| vehicle_auxiliary_power_w | Number, W | Time-based auxiliary load; 400 W startup default, replaced by live or retained power. See [Live data](LIVE-DATA.md). |
| vehicle_consumption_values_wh_per_m | 10 numbers, Wh/m | Distance-based coefficients, probably by speed (see below). |
| vehicle_altitude_gain_consumption_wh_per_m | Number, Wh/vertical m | Ascent coefficient. Profiles hold 6.42 (copied); 6.35 is sent, from the Android Auto half's model (see below). |
| vehicle_altitude_loss_consumption_wh_per_m | Number, Wh/vertical m | Descent coefficient; retain the positive value. Profiles hold 4.33 (copied); 5.63 is sent (see below). Apple's precise application is unresolved. |

For scale, 0.2254 Wh/m equals 225.4 Wh/km; a 400 W load over one hour uses 400 Wh. These conversions do not specify Apple's complete routing formula.

### Whose the numbers are, and what the ten positions seem to be

The ten consumption values and the 21 `energy_w_per_h` numbers of the bundled Ioniq 5 profile (and the EV6's, copied from it) aren't Hyundai's. They are, number for number, those [augard/evmaps](https://github.com/augard/evmaps) has for a Porsche Taycan (`KiaMaps/Core/Vehicle/PorscheParameters.swift`). The Ioniq 6's consumption values are the same ones × 0.87. Nothing in them was measured on an E-GMP car.

[xwtk/projection.ev-routing](https://github.com/xwtk/projection.ev-routing) (GPL-3.0) documents the ten positions as constant speeds: 27, 45, 60, 75, 90, 100, 110, 120, 130 and 140 km/h. By its own account the first is only known to be about 25 to 30, and the last two are inferred, not measured. Credit for this finding is theirs; no code or tables were taken from it. We haven't confirmed it with an iPhone. What we have ourselves fits it: read that way, the values from 100 km/h up are within about 7 % of our own model for the Ioniq 5, which was fitted to logs.

We use it for one thing: the last five values, as 100 to 140 km/h, are what a car's learned highway consumption is compared with. All ten then move by the same factor, so a wrong speed for a position would make that factor somewhat wrong, but not the shape of the values.

The bundled Ioniq 5 consumption object, before runtime auxiliary replacement:

```json
{
  "model_id": 12582921,
  "vehicle_parameters": {
    "vehicle_auxiliary_power_w": 400.0,
    "vehicle_consumption_values_wh_per_m": [0.2254000186920166, 0.18230000734329224, 0.19320000410079957, 0.21390001773834227, 0.1721000075340271, 0.1721000075340271, 0.18310000896453857, 0.2052000045776367, 0.2266000032424927, 0.25840001106262206],
    "vehicle_altitude_gain_consumption_wh_per_m": 6.42,
    "vehicle_altitude_loss_consumption_wh_per_m": 4.33
  }
}
```

## From the Android Auto half's model (combined mod)

In the combined mod (`egmp-aa-ev`, [#42](https://github.com/Open-HMG/projection-ev-routing/issues/42)), the Android Auto half learns the car and hands the relay service what it learned. When the iPhone asks for the status, `RelayState` reads it and `ModelContracts` builds the contracts from it, unless the owner chose a **Battery capacity** (that override still selects a bundled variant):

| Field | Sent | From |
|---|---|---|
| `vehicle_energy_axis_wh`, `vehicle_charge_axis_w` | the DC charge curve Google Maps gets (block 4.1) | relay `dc_curve`: the model's curve, learned per 10 % band from the car's DC stops, at the learned usable capacity |
| `energy_w_per_h` | the profile's reference sequence × capacity / 77,400 | as the bundled variants were made; its meaning is unresolved |
| `efficiency_factor` | the profile's (0.95, also the model's charge efficiency) | |
| current energy (status) | the BMS available energy (HEV `0x31`) | instead of SOC × capacity; the capacity is the learned usable one (relay `capacity_wh`) |
| `vehicle_altitude_gain_consumption_wh_per_m` | m g / 3600 × (1 + 0.06) = 6.35 | the model's mass (2,200 kg) and drivetrain loss (6 % of wheel power) |
| `vehicle_altitude_loss_consumption_wh_per_m` | m g / 3600 × (1 − 0.06) = 5.63 | the same, for regen; the copied 4.33 assumed far less back. **Needs a hilly route to check.** |
| `vehicle_consumption_values_wh_per_m` | the profile's × a factor (0.90–1.30) + the cold's Wh/km | relay `consumption`: this car's learned highway level, and the cold penalty Google Maps gets ([ENERGY-MODEL.md](../../docs/ENERGY-MODEL.md), "What Apple Maps gets from it"). Setting `carplay_learned_consumption`, off by default: then the profile's values |

The relay's `consumption` is `1 <level|-> <n> <coldAdd> <tempC|->`: a format number, the learned Wh/km at 100 to 140 km/h (`-` with nothing learned), the stretches it is the mean of, the cold's Wh/km, and the temperature that is for (`-`: none read yet). A value that can't be right (the cold outside 0–270 Wh/km, or a result outside 0.03–0.9 Wh/m) is refused whole and logged once.

The contracts are fixed for the session, as the Android Auto half does, so Maps doesn't re-plan for a learned change mid-route. The one thing that may change on the way is the cold ([Live data](LIVE-DATA.md)). With nothing learned yet (or without the combined mod's relay), the bundled profiles are used exactly as before. At 77.4 kWh the generated Ioniq 5 contract matches the hand-made one except the 53–80 % plateau: 135 kW from the Android Auto half's field data against 160 kW (10→80 % on a 350 kW charger: 19.0 min against 17.4; `hmgapi-mod/test/ContractTest.java`). The EV6 and Ioniq 6 get the same charging model as the Android Auto half sends Google for them, instead of their copied values.

## Profiles and editing

- [Ioniq 5 profiles](../vehicles/hyundai/ioniq-5/profiles.json).
- [EV6 profiles](../vehicles/kia/ev6/profiles.json): copied numerical values are **unvalidated and likely inaccurate**.

The runtime requires the array lengths above, two connectors, a 77,400 Wh reference capacity and either a prepared variant within 1,000 Wh of the BMS value or a plausible value to scale the nearest one to. These are implementation constraints, not universal Apple-model rules. The builder signs one mod containing the profiles listed in [release.json](../release.json). Vehicle-specific parts select one model-family profile at Apply; runtime selects its capacity variant. Profile edits require rebuilding and signing the package.

Keep units explicit, preserve array alignment and validate changes against measured charging/trip data. Installation success establishes neither calibration accuracy nor the unresolved interpolation/efficiency/index-selection semantics. See [Vehicle profiles](PROFILE.md) and [Validation](VALIDATION.md).
