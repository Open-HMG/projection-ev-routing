#!/usr/bin/env python3
"""Generate the Ioniq 5 vehicle energy model (SensorBatch field 23 payload).

Replaces the Ford-derived prototype template with Ioniq 5 values per
docs/ENERGY-MODEL.md:

  block 1   vehicle info (Google's VEM v1.2 VehicleInfo): mass, 77.4 kWh LR
            pack, live energy patched in at runtime (fixed-width 5-byte
            varint, see placeholder below), live HVAC state (1.5) and pack
            temperature (1.8), max charging rate (1.10)
  block 2   road load from the owner's rolldown test:
            F(v) = 196 N + 0.493 N/(m/s)^2 * v^2   (B unfittable, set 0)
  block 3   drivetrain loss map: spin loss 300 W + 40 W/(m/s) plus 6% of
            wheel power  (~91% battery->wheel at 100 kW, matching Ford's map)
  block 4   (v1.2: max REGEN power vs energy; egmp has always sent the charge
            curve here, the Ford sample's shape: car test #4 settles it)
            max DC charge power vs energy: E-GMP 800 V curve, ~235 kW peak,
            160 kW to 80%, then the voltage taper (~50 kW avg 80-90%, ~22 kW
            avg 90-100%, the car's own charge-time estimate)
  block 5   battery internal loss: I^2R with R = 0.1 ohm at 650 V
  block 2   + cold: road load A raised at runtime from the live outside temp
            (COLD_DELTA_A, patched by EvModelSender)
  block 7   aux/HVAC power vs outside temp (Q4 only, like the Ford sample):
            driving heater 3.0 kW at -6.7 C, 6.5 kW at -24.4 C, 400 W mild,
            950 W at 45 C
  block 8   charge-time tables per charger power, integrated from block 4
            with AC limits (10.9 kW onboard, 1.44 kW L1); the 250 and 325 kW
            rows are Tesla Superchargers (~500 V cabinets, boost-limited flat
            97 kW to 90%).
            Each point is (Wh still needed to reach full, seconds to full),
            descending, like Ford's DC rows - NOT (energy, seconds from empty)
  omitted   1.9 peak motor power and 1.11 heat pump (trim-dependent; v1.2
            needs them only for "lightweight predictions"), 1.12, 6, 9, 10

Capacity scaling: blocks 4.1 and 8.1 are defined for the 77.4 kWh reference
pack, but charging limits follow SOC (BMS taper by cell voltage), not absolute
energy. The head unit sends the LEARNED usable capacity in 1.4 (~62.9 kWh on
the owner's car), so it rescales every energy axis (4.1 energy_wh, 8.1
energy_wh) and every 8.1 seconds value by k = capacity / 77400 at runtime:
same power at the same SOC, k x the energy per segment. Without this, "100%" (62.9 kWh) lands
at ~81% of the reference curve, before the taper, and Maps predicted 28->100%
in 16 min on a 180 kW charger.

Flow: generate protobuf text -> protoc --encode -> widen the current-energy
and capacity varints to 5 bytes, and every 4.1/8.1 energy axis and 8.1 seconds
varint to SCALE_WIDTH bytes (length prefixes rebuilt) -> wrap as the AA
message [0x80 0x03][BA 01 len][model] -> emit EvModelTemplate.java with the
patch offsets and reference values.

Outputs:
  dist/ioniq5_model.txt    generated protobuf text (review/diff aid)
  dist/ev_model.bin        bare VehicleEnergyModel (protoc --decode checks)
  dist/ev_batch.bin        the full AA message the head unit queues
  gpm-ev/src/com/google/android/projection/protocol/EvModelTemplate.java
"""

import hashlib
import struct
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from protoutil import (  # noqa: E402
    fixed_varint,
    iter_fields,
    parse_fields,
    read_varint,
    write_varint,
)

ROOT = Path(__file__).resolve().parent.parent
PROTO = ROOT / "reference/vehicle_energy_model.proto"
OUT_TXT = ROOT / "dist/ioniq5_model.txt"
OUT_MODEL = ROOT / "dist/ev_model.bin"
OUT_BATCH = ROOT / "dist/ev_batch.bin"
OUT_JAVA = (
    ROOT
    / "gpm-ev/src/com/google/android/projection/protocol/EvModelTemplate.java"
)

CAPACITY_WH = 77400  # 2022 Ioniq 5 LR (US) reference pack; runtime sends the learned capacity
# 1.2 is the vehicle's mass in kg (Google's VEM v1.2: VehicleInfo.mass_kilograms; Maps' demo
# models send 2000-3175). Until 0.8.x egmp sent 2400 here as a "~3% reserve" Wh. A 2023 US
# Ioniq 5 weighs 1,950 kg (RWD LR) to 2,115 kg (AWD LR) at curb; plus a driver and some load:
MASS_KG = 2200
# 1.5 HVAC status (0 unknown, 1 off, 2 on) and 1.8 battery temperature (C): live, patched
# by EvModelSender (one byte at HVAC_OFFSET, float bits at BATT_TEMP_OFFSET).
HVAC_PLACEHOLDER = 0
BATT_TEMP_PLACEHOLDER_C = 25.0
PLACEHOLDER_WH = 50000
ENERGY_WIDTH = 5
CAPACITY_WIDTH = 5   # runtime-patchable too (learned from BMS energy / SOC)
AIR_DENSITY = 1.225  # kg/m^3 at 15 C sea level
OUTSIDE_TEMP_C = 15.0  # placeholder; EvModelSender patches the live outside temp

# Road load from reference/IONIQ5 roll-down test.xlsx (A, B, C).
ROAD_LOAD = (196.0, 0.0, 0.493)

# Road load per model, picked at runtime by the head unit's product id
# (ro.build.product, e.g. CVEV.USA...): (product prefix, A in N, C in
# N/(m/s)^2). Models not listed send ROAD_LOAD. The cold penalty
# (COLD_DELTA_A) is added on top either way.
#   EV6 (CV): fitted on 84 steady 10 km stretches of a 2022 EV6 AWD's logs
#   (issue #13, ~1000 km, mostly interstate, 5-28 C): the Ioniq 5 values
#   predicted 234 Wh/km at 120 km/h, the EV6 used ~193 (climate power
#   measured and taken out). Highway data can't separate A from C; any C in
#   0.35-0.45 with its matching A fits within 3 Wh/km. 0.40 (CdA ~0.65 m^2,
#   a lower, sleeker body than the Ioniq 5's ~0.80) and A = 180 N (rolling
#   resistance ~0.0085 at ~2150 kg) are the physical pair.
#   tools/analyze_drive_logs.py reproduces the fit.
#   Ioniq 5 (NEEV, NEEV23, NEEV23SE): fitted on 81 stretches of a 2023 Ioniq 5's
#   logs (issue #22, ~780 km, interstate out and back at ~114 km/h, 16-38 C;
#   one motor drove, by its trip counters). The rolldown values above came out
#   16% high (18% at 90 km/h and up), the same either way, so not wind. With
#   C = 0.40, A = 190 N fits all stretches; it comes out 1% high (2% at 90 km/h
#   and up), a little margin for AWD cars, whose second motor this one lacked.
#   The rolldown car was a 2120 kg AWD; real cars on both E-GMP bodies run
#   close to A 180-190 N, C 0.40 so far.
#   Ioniq 6 (CEEV): an estimate, not a fit (no Ioniq 6 logs with speed yet).
#   EPA highway figures put it at ~0.77 of the Ioniq 5's energy (RWD long range
#   on 18", 127 vs 98 MPGe; ~0.87 for AWD on 20"). An owner's road trip agrees:
#   Maps planned 42% for 72 miles from the rolldown values, the car used 27%
#   (0.64; 0.75 of the Ioniq 5's fitted values). A 175 N, C 0.30 (CdA ~0.49 m^2:
#   Cd ~0.21-0.22 on ~2.3 m^2) is 0.81 of the Ioniq 5's road force at 113 km/h:
#   a little on the safe side for the 20" AWD trims. It learns with PRIOR_OTHER
#   (HmgApiEntry.roadFitted) until logs fit it.
CAR_ROAD_LOAD = [
    ("CV", 180.0, 0.40),
    ("NEEV", 190.0, 0.40),
    ("CEEV", 175.0, 0.30),
]

# Drivetrain loss: spin(v) + 6% of wheel power. Spin grows with speed like
# Ford's map (450 W @ 0 -> 2.7 kW @ 36 m/s) but leaner. Negative x = regen
# (experiment: sint32 allows it, Ford omits it; whether the planner uses it
# is unknown - validate on a hilly route).
DL_SPEEDS_MPS = [0.0, 5.0, 10.0, 15.0, 20.0, 25.0, 30.0, 35.0]
DL_POWERS_W = [-150000, -100000, -50000, -20000,
               0, 10000, 25000, 50000, 75000, 100000, 150000, 191000]
DL_SPIN_W = 300.0          # spin/inverter loss at standstill, W
DL_SPIN_W_PER_MPS = 40.0   # and its growth with speed
DL_SPIN = lambda v: DL_SPIN_W + DL_SPIN_W_PER_MPS * v
DL_FRACTION = 0.06

# Max DC charge power vs absolute battery energy (reference pack; the head
# unit rescales the axis to the learned capacity, so read each point as SOC).
#
# Bulk (<=80%): full 3C from 0% (no low-SOC ramp-in), plateau to ~50%, then
# a step down to 135 kW held to 80%. The step-down is thermal (heat added THIS
# session), not absolute SOC: it lands ~55-60% from a 0% start, ~65-70% from
# 10%, ~75-80% from 30%. An energy-indexed model can't express that, so the
# step sits at 53%. With 160 kW there, 10->80% on a 350 kW charger was
# ~17.5 min on the reference pack (owner's logbook, a hot pack; Hyundai's
# official 18); with 135 kW it is 19.0, closer to what packs reach in practice
# (see the plateau note below).
#
# Top end (>80%): the car's own charge-time estimate, which the owner confirms
# is realistic for this car: 80->90% = 8 min and 90->100% = 18 min on a
# 350 kW charger at the learned 62.9 kWh (k = 0.813), i.e. ~50 kW average
# charger-side over 80-90% and ~22 kW over 90-100%. The voltage taper starts
# right at 80% and is the same on every charger above ~60 kW. It replaces the
# earlier 2022-23 fit (150 kW after a 300 s thermal pause at ~81%, 60/35/15 kW
# at 90/95/100%), which made 90->100% ~12.5 min. The thermal pause is gone:
# the slow taper covers 80->90% on every charger, and the EA history fits as
# well or better without it. A slow top is also what makes Maps plan
# departures well below 100%. Verified against the EA history: see
# docs/ENERGY-MODEL.md "Field findings".
#
# 53-80% plateau: 135 kW (was 160). A 2022 EV6's DC stops (issue #13) held
# 120-125 kW battery-side from 45 to 80% at a 20-28 C pack, even after the
# car's own preconditioning had finished (it stops heating at ~22 C), and
# the owner's 2024-26 EA sessions ran 1.2-1.3x the 160 kW model. 46->83% on
# a 350 kW charger took 12.8 min; 160 kW said 9.4.
CHARGE_CURVE = [
    (0, 230000),       # full send from 0%
    (20000, 235000),   # ~26%: peak
    (38700, 228000),   # 50%: plateau end
    (41022, 135000),   # 53%: thermal step-down (see note above)
    (61920, 135000),   # 80%: end of the bulk; the voltage taper starts here
    (62694, 70000),    # 81%
    (65790, 48500),    # 85%
    (69660, 33500),    # 90%  (80->90% at k = 0.813: 8.0 min)
    (73530, 25500),    # 95%
    (75852, 17000),    # 98%
    (77400, 12000),    # 100% (90->100% at k = 0.813: 18.0 min)
]

# 1.10 max charging rate (v1.2 VehicleInfo.maximum_charging_rate_watts): the curve's peak.
MAX_CHARGING_RATE_W = max(p for _, p in CHARGE_CURVE)
# 1.9 peak motor power (v1.2 VehicleInfo.peak_motor_power_watts), by trim: E-GMP long range RWD
# 168 kW, AWD 239 kW, standard range 125 kW (2023 US Ioniq 5 / EV6 / Ioniq 6). The template
# carries RWD; EvModelSender patches AWD (front motor energy seen) or SR (small learned pack).
MOTOR_RWD_W, MOTOR_AWD_W, MOTOR_SR_W = 168000, 239000, 125000

# ---- the winter add-on (setting winter_model, off by default): appended to the model at runtime,
# so it can be switched. Protobuf merges the repeated fields of a second block 8 into the
# first, and blocks 6 and 10 are new. All of it is untested on Maps.
#  6   auxiliary_drain_at_time [0]: the live climate + battery heater power (W), patched; Maps
#      holds it for > 15 min, then falls back to block 7 by outside temp
#  8.2 charging_curves_at_temperature: the 8.1 rows capped by pack temperature, from the owner's
#      cold-pack log (<10 C ~90 kW, <15 C ~120 kW, <20 C ~160 kW; ENERGY-MODEL.md "field
#      findings"), and the warm curve from 22 C; Maps picks by 1.8 (live pack temp)
#  10  battery_preconditioning: ASSUMED E-GMP values (no measurements): target pack temp by
#      charger power, ~5 kW heater, ~120 Wh per degree for the pack, no preconditioning
#      under ~10 % battery, at most ~8 C rise while charging
WINTER_TEMPS = [(5.0, 90000), (12.0, 120000), (18.0, 160000), (22.0, None)]
WINTER_CHARGERS_W = [350000, 330000, 325000, 320000, 260000, 250000, 240000, 200000, 150000,
                     100000, 50000]
WINTER_STEPS = list(range(200, 19, -20)) + [10, 4, 1]   # every 10 %, then 5, 2, 0.5 %
AUX_DRAIN_PLACEHOLDER_W = 50000
PRECOND_TARGETS = [(50000, 15.0), (150000, 22.0), (350000, 25.0)]
PRECOND_POWER_W = 5000
PRECOND_WH_PER_C = 120
PRECOND_MIN_WH = 7700          # ~10 % of the reference pack
PRECOND_MAX_RISE = [(50000, 5.0), (150000, 8.0), (350000, 8.0)]

# Battery internal loss: I^2R, R = 0.1 ohm, ~650 V nominal.
BL_OHM = 0.1
BL_VOLT = 650.0
BL_POWERS_W = list(range(0, 200001, 25000))

# Single warm-pack model: for road-trip planning the car preconditions on the
# way to a charger, so the ideal-temp curve is the realistic one. Measured
# cold-pack caps (not shipped; see docs/ENERGY-MODEL.md "field findings"):
# <20C ~160 kW, <15C ~120 kW, <10C ~90 kW.

# Cold weather. Owner anchors (highway, trip computer):
#   -12 F (-24.4 C) at 60 mph: ~1.6 mi/kWh (625 Wh/mi)
#    20 F ( -6.7 C) at 65 mph: ~2.3 mi/kWh (435 Wh/mi)
# The warm model gives ~285-315 Wh/mi there. The gap is split between a
# time-based part (cabin + pack heating while driving, the aux table below,
# looked up server-side by the live outside temp in 1.7) and a distance-based
# part (cold tyres, denser air, drivetrain/battery losses) carried as extra
# road load A, which EvModelSender patches from the live outside temp. All
# heater power would mean ~20 kW at -24 C and absurd numbers at city speeds.
# Heater anchors are assumptions (3.0 kW at -6.7 C, 6.5 kW at -24.4 C);
# COLD_DELTA_A is then solved so the anchors come out exact
# (see docs/ENERGY-MODEL.md "Cold weather").
COLD_DELTA_A = [  # (outside temp C, extra road load A in N), linear between
    (10.0, 0.0), (-6.7, 156.0), (-24.4, 483.0), (-35.0, 679.0),
]

# Aux/HVAC power vs outside temp (Q4), driving: electronics ~400 W floor at
# mild temps (the car's live readouts), A/C above 24 C, heater below 10 C
# rising to the cold anchors above.
AUX_TABLE = [
    (-35.0, 8600), (-30.0, 7600), (-24.4, 6500), (-20.0, 5630),
    (-15.0, 4640), (-10.0, 3650), (-6.7, 3000), (-5.0, 2750), (0.0, 2000),
    (5.0, 1250), (10.0, 500), (18.0, 400), (24.0, 400), (30.0, 550),
    (35.0, 700), (40.0, 850), (45.0, 950),
]

# Tesla Superchargers. Google Maps lists them by cabinet:
#   250 kW  V3 cabinet (V3 posts, and V4 posts on a V3 cabinet)
#   325 kW  V4 posts on an upgraded V3 cabinet ("V3.5")
#   500 kW  V4 cabinet (up to 1000 V)
# The 250 and 325 kW sites run at ~500 V, so a pre-2025 E-GMP pack (800 V)
# charges through the car's boost converter: flat ~97 kW from 0 to 90%, no
# thermal step-down or pause, then the normal taper. Owners report a 96-97 kW
# peak (the first fit used one owner's 105 kW; the lower figure keeps Tesla
# stops conservative, and a pessimistic Tesla row also steers Maps toward
# 800 V stations). Only the 500 kW V4 cabinet charges the pack at full
# speed, so it stays on the 800 V profile (it is above the 350 kW row).
# Maps keys the time tables by charger power only (no voltage, no network),
# so the boost limit has to live in those rows.
SUPERCHARGERS_W = (250000, 325000)
SUPERCHARGER_FLAT_W = 97000
SUPERCHARGER_FLAT_TO_WH = 69660  # 90%

# Charger powers for the time tables (DC + 10.9 kW AC + 1.44 kW L1).
# 260/240 and 330/320 kW are ordinary 800 V rows bracketing the Supercharger
# rows, so a non-Tesla station near 250 or 325 kW isn't matched or
# interpolated onto them.
CHARGERS_W = [350000, 330000, 325000, 320000, 260000, 250000, 240000,
              200000, 175000, 150000, 125000, 100000, 50000, 25000, 10900,
              1440]
# 8.1 grid: GRID_WH = 0.5% of capacity, each cell integrated in GRID_SLICES
# midpoint slices (the curve has knees at 53% and 80-81%). Rows list headroom
# (in grid cells) every 5% from 100% down to 10%, every 1% below that, and a
# last point at 0.5%: the taper near full is where the time goes.
GRID_WH = 387
GRID_SLICES = 4
HEADROOM_STEPS = list(range(200, 19, -10)) + list(range(18, 1, -2)) + [1]

# The 4.1 curve is charger-side power (what the dash/EA report). The time
# tables integrate battery-side energy, so scale by the charge efficiency:
# I^2R + cooling/pumps. Fitted against 125 real EA sessions (see
# tools/analyze_charge_history.py); eta = 1.0 biases the model ~1.8 min fast.
CHARGE_ETA = 0.95  # fitted on two deep warm sessions (0.955, 0.944)
# AC rows: the on-board charger loses more. A 2022 EV6 on a 10.9 kW-class
# circuit put 9.3-9.7 kW into the battery over 2-4 h sessions (issue #13).
AC_ETA = 0.89
AC_MAX_W = 20000   # charger rows at or below this are AC

# BMS energy (1.3) against display SOC is a line that would reach 0 at about
# this display SOC (%) (2022 EV6: 2.32, 2023 Ioniq 5: 2.27; fitted on parked
# rows). Capacity is learned as the energy at 100% display on that line.
# Near empty the energy leaves the line and reaches 0 with the display (2025
# Ioniq 6, driven to 0%, issue #43), so the offset fades to 0 below
# ENERGY_ZERO_RAMP_PCT (energy, % of capacity). The battery % curve (sensor
# 26) and the energy estimated from the SOC both use this.
ENERGY_ZERO_PCT = 2.3
ENERGY_ZERO_RAMP_PCT = 20.0

# Runtime-scaled varints (4.1 energy_wh, 8.1 energy_wh and seconds) are
# widened to this many bytes: 21 bits, room for 2 097 151. The largest
# reference value is the 1.44 kW row's ~204 000 s; capacity is capped at
# 90 kWh on the car (k <= 1.17), so scaled values always fit.
SCALE_WIDTH = 3
SCALE_MAX_CAPACITY_WH = 90000  # EvModelSender.CAP_MAX_WH
# Learned DC charge curves (ChargeLearn): the 4.1 powers are multiplied by a learned
# scale per SOC band, within these bounds, and the 8.1 rows recomputed from them on the
# car (EvModelSender, the same integration as charge_table()).
CHARGE_SCALE_MIN = 0.25
CHARGE_SCALE_MAX = 1.2


def interp_curve(energy_wh: float) -> float:
    """Max charge power at a given energy, linear on CHARGE_CURVE."""
    pts = CHARGE_CURVE
    if energy_wh <= pts[0][0]:
        return float(pts[0][1])
    if energy_wh >= pts[-1][0]:
        return float(pts[-1][1])
    for (e0, p0), (e1, p1) in zip(pts, pts[1:]):
        if e0 <= energy_wh <= e1:
            return p0 + (p1 - p0) * (energy_wh - e0) / (e1 - e0)
    raise AssertionError


def charger_power(charger_w: int, energy_wh: float, cap_w=None) -> float:
    """Charger-side power at this energy on this charger (capped at cap_w: a cold pack)."""
    if charger_w in SUPERCHARGERS_W:
        if energy_wh < SUPERCHARGER_FLAT_TO_WH:
            p = float(SUPERCHARGER_FLAT_W)
        else:
            p = min(SUPERCHARGER_FLAT_W, interp_curve(energy_wh))
    else:
        p = min(charger_w, interp_curve(energy_wh))
    return p if cap_w is None else min(p, cap_w)


def charge_eta(charger_w: int) -> float:
    """Charger-side to battery-side efficiency on this charger."""
    return AC_ETA if charger_w <= AC_MAX_W else CHARGE_ETA


def cumulative_table(charger_w: int, cap_w=None) -> list[tuple[int, float]]:
    """Seconds to charge from empty to each GRID_WH step on this charger
    (ascending absolute energy, (0, 0) first). Used to build the 8.1 rows and
    by the analysis/plot tools."""
    out = [(0, 0.0)]
    seconds = 0.0
    de = GRID_WH / GRID_SLICES
    for i in range(1, CAPACITY_WH // GRID_WH + 1):
        e0 = (i - 1) * GRID_WH
        for j in range(GRID_SLICES):
            # slice midpoint power, charger-side; scale to battery-side energy
            p = charger_power(charger_w, e0 + (j + 0.5) * de, cap_w)
            seconds += 3600.0 * de / (p * charge_eta(charger_w))
        out.append((i * GRID_WH, seconds))
    return out


def charge_table(charger_w: int, cap_w=None, steps=None) -> list[tuple[int, int]]:
    """The 8.1 row: (headroom Wh still needed to reach full, seconds to full
    from there), descending headroom like Ford's DC rows, no (0, 0) point
    (zero varints are not encoded, so they could not be runtime-scaled)."""
    cum = cumulative_table(charger_w, cap_w)
    full = cum[-1][1]
    n = len(cum) - 1
    return [(CAPACITY_WH - cum[n - j][0], round(full - cum[n - j][1]))
            for j in (HEADROOM_STEPS if steps is None else steps)]


def gen_text() -> str:
    L = []
    a = L.append
    a("battery {")
    a(f"  mass_kg {{ value: {MASS_KG} }}")
    a(f"  current_energy_wh {{ value: {PLACEHOLDER_WH} }}")
    a(f"  capacity_wh {{ value: {CAPACITY_WH} }}")
    a(f"  hvac_status: {HVAC_PLACEHOLDER}")
    a(f"  air_density: {AIR_DENSITY}")
    a(f"  outside_temp_c: {OUTSIDE_TEMP_C}")
    a(f"  battery_temp_c: {BATT_TEMP_PLACEHOLDER_C}")
    a(f"  peak_motor_power_w: {MOTOR_RWD_W}")
    a(f"  max_charging_rate_w: {MAX_CHARGING_RATE_W}")
    a("}")
    a("road_load {")
    a(f"  a_n {{ value: {ROAD_LOAD[0]} }}")
    a(f"  b_n_per_mps {{ value: {ROAD_LOAD[1]} }}")
    a(f"  c_n_per_mps2 {{ value: {ROAD_LOAD[2]} }}")
    a("}")
    a("drivetrain_loss {")
    for v in DL_SPEEDS_MPS:
        a("  rows {")
        a(f"    speed_mps: {v}")
        for p in DL_POWERS_W:
            loss = round(DL_SPIN(v) + DL_FRACTION * abs(p))
            a(f"    points {{ x: {p} y {{ value: {loss} }} }}")
        a("  }")
    a("}")
    a("max_regen_power {")
    for e, p in CHARGE_CURVE:
        a(f"  at_energy {{ energy_wh: {e} power_w: {p} }}")
    a("}")
    a("battery_loss {")
    for p in BL_POWERS_W:
        loss = round(BL_OHM * (p / BL_VOLT) ** 2)
        a(f"  points {{ x: {p} y {{ value: {loss} }} }}")
    a("}")
    for t, w in AUX_TABLE:
        a(f"aux_drain_at_temp {{ outside_temp_c: {t} total_drain_w {{ value: {w} }} }}")
    a("charge_time {")
    for c in CHARGERS_W:
        a("  by_charger_power {")
        a(f"    charger_power_w: {c}")
        for h, t in charge_table(c):
            a(f"    points {{ energy_wh: {h} seconds: {t} }}")
        a("  }")
    a("}")
    return "\n".join(L) + "\n"


def gen_winter_text() -> str:
    """The winter add-on: blocks 6, 8.2 and 10 (see WINTER_*)."""
    L = []
    a = L.append
    a(f"aux_drain_at_time {{ relative_time_s: 0 drain_w {{ value: {AUX_DRAIN_PLACEHOLDER_W} }} }}")
    a("charge_time {")
    for t, cap in WINTER_TEMPS:
        a("  by_temp {")
        a(f"    temp_c: {t}")
        for c in WINTER_CHARGERS_W:
            a("    curves {")
            a(f"      charger_power_w: {c}")
            for h, sec in charge_table(c, cap, WINTER_STEPS):
                a(f"      points {{ energy_wh: {h} seconds: {sec} }}")
            a("    }")
        a("  }")
    a("}")
    a("battery_preconditioning {")
    for w, t in PRECOND_TARGETS:
        a(f"  target_temp_at_input_power {{ input_power_w: {w} temp_c: {t} }}")
    a(f"  conditioning_power_w: {PRECOND_POWER_W}")
    for w, t in PRECOND_TARGETS:
        a(f"  energy_for_preconditioning {{ target_temp_c: {t} energy_wh: {round(PRECOND_WH_PER_C * (t - 5.0))} }}")
    a(f"  min_battery_level_wh: {PRECOND_MIN_WH}")
    for w, t in PRECOND_MAX_RISE:
        a(f"  max_temp_increase_at_station {{ input_power_w: {w} temp_c: {t} }}")
    a("}")
    return "\n".join(L) + "\n"


_WINTER_MSGS = {(6,), (6, 3), (8,), (8, 2), (8, 2, 2), (8, 2, 2, 2)}
_WINTER_VARINTS = {
    (6, 3, 1): "aux",       # aux_drain_at_time[0].drain_w.value (live)
    (8, 2, 2, 2, 1): "axis",  # by_temp...points.energy_wh (headroom to full), x k
    (8, 2, 2, 2, 2): "time",  # by_temp...points.seconds, x k
}


def _widen_winter(buf, start: int, end: int, path: tuple, marks: list) -> bytearray:
    out = bytearray()
    for num, f in iter_fields(buf, start, end):
        p = path + (num,)
        if f.wire == 2 and p in _WINTER_MSGS:
            sub_marks: list = []
            sub = _widen_winter(buf, f.val_off, f.val_off + f.val_len, p, sub_marks)
            out += write_varint(num << 3 | 2) + write_varint(len(sub))
            base = len(out)
            out += sub
            marks.extend((k, base + o, v) for k, o, v in sub_marks)
        elif f.wire == 0 and p in _WINTER_VARINTS:
            v, _ = read_varint(buf, f.val_off)
            out += write_varint(num << 3)
            marks.append((_WINTER_VARINTS[p], len(out), v))
            out += fixed_varint(v, SCALE_WIDTH)
        else:
            out += buf[f.tag_off : f.val_off + f.val_len]
    return out


def build_winter() -> tuple[bytes, int, list, list]:
    """The add-on's bytes (fields of VehicleEnergyModel, to append), its aux-drain offset
    and its capacity-scaled marks (axis, time), checked against charge_table()."""
    text = gen_winter_text()
    r = subprocess.run(
        ["protoc", "-I", str(PROTO.parent), "--encode=vem.VehicleEnergyModel", PROTO.name],
        input=text.encode(), capture_output=True)
    assert r.returncode == 0, r.stderr.decode()
    canonical = bytes(r.stdout)
    marks: list = []
    out = _widen_winter(canonical, 0, len(canonical), (), marks)
    aux = [o for k, o, v in marks if k == "aux"]
    assert len(aux) == 1 and [v for k, o, v in marks if k == "aux"] == [AUX_DRAIN_PLACEHOLDER_W]
    axis = [(o, v) for k, o, v in marks if k == "axis"]
    times = [(o, v) for k, o, v in marks if k == "time"]
    want = [pt for _t, cap in WINTER_TEMPS for c in WINTER_CHARGERS_W for pt in charge_table(c, cap, WINTER_STEPS)]
    assert [v for _, v in axis] == [h for h, _ in want] and [v for _, v in times] == [t for _, t in want]
    assert protoc_decode(bytes(out)) == protoc_decode(canonical), "widened add-on decodes differently"
    return bytes(out), aux[0], axis, times


def widen_quantity(model: bytearray, bf: dict, batt, num: int, width: int) -> int:
    """Widen battery field num's Quantity.value varint to width bytes in place.

    Fixes the Quantity and Battery length prefixes and KEEPS THE Field OBJECTS
    CURRENT (callers re-parse using batt.val_len). Returns the varint's
    absolute offset within the model.
    """
    q = parse_fields(model, bf[num].val_off, bf[num].val_off + bf[num].val_len)
    assert set(q) == {1}, "Quantity must carry only field 1 (value)"
    cur = q[1]
    delta = width - cur.val_len
    assert delta > 0 and cur.val_len == 3, cur.val_len
    val, _ = read_varint(model, cur.val_off)
    model[cur.val_off : cur.val_off + cur.val_len] = fixed_varint(val, width)
    for f in (bf[num], batt):
        assert f.len_len == 1 and f.val_len + delta < 0x80
        model[f.len_off] = f.val_len + delta
        f.val_len += delta
    return cur.val_off


def widen_runtime_fields(model: bytearray) -> tuple[int, int]:
    """Widen current_energy (1.3) and capacity (1.4) for in-place patching.

    Returns (energy_offset, capacity_offset) within the model. Energy (field 3)
    is widened first: its splice shifts capacity's offset, so capacity is
    located from a fresh parse afterwards.
    """
    top = parse_fields(model, 0, len(model))
    assert set(top) == {1, 2, 3, 4, 5, 7, 8}, f"unexpected top fields {sorted(top)}"
    batt = top[1]
    bf = parse_fields(model, batt.val_off, batt.val_off + batt.val_len)
    assert set(bf) == {2, 3, 4, 5, 6, 7, 8, 9, 10}, f"unexpected battery fields {sorted(bf)}"
    energy_off = widen_quantity(model, bf, batt, 3, ENERGY_WIDTH)
    bf = parse_fields(model, batt.val_off, batt.val_off + batt.val_len)
    cap_off = widen_quantity(model, bf, batt, 4, CAPACITY_WIDTH)
    return energy_off, cap_off


# Message fields to descend into, and the varints to widen, by field path.
_SCALE_MSGS = {(4,), (4, 1), (8,), (8, 1), (8, 1, 2)}
_SCALE_VARINTS = {
    (4, 1, 1): "axis",      # max_regen_power.at_energy.energy_wh (filled with the charge curve)
    (4, 1, 2): "power",     # max_regen_power.at_energy.power_w (learned per car: ChargeLearn)
    (8, 1, 2, 1): "axis",   # charge_time...points.energy_wh (headroom to full)
    (8, 1, 2, 2): "time",   # charge_time...points.seconds (time to full)
}


def _widen_scaled(buf, start: int, end: int, path: tuple, marks: list) -> bytearray:
    """Re-encode buf[start:end] with the _SCALE_VARINTS widened to SCALE_WIDTH.

    Length prefixes of every enclosing message are rebuilt. Appends
    (kind, offset in the returned bytes, value) to marks in wire order.
    """
    out = bytearray()
    for num, f in iter_fields(buf, start, end):
        p = path + (num,)
        if f.wire == 2 and p in _SCALE_MSGS:
            sub_marks: list = []
            sub = _widen_scaled(buf, f.val_off, f.val_off + f.val_len, p, sub_marks)
            out += write_varint(num << 3 | 2) + write_varint(len(sub))
            base = len(out)
            out += sub
            marks.extend((k, base + o, v) for k, o, v in sub_marks)
        elif f.wire == 0 and p in _SCALE_VARINTS:
            v, _ = read_varint(buf, f.val_off)
            out += write_varint(num << 3)
            marks.append((_SCALE_VARINTS[p], len(out), v))
            out += fixed_varint(v, SCALE_WIDTH)
        else:
            out += buf[f.tag_off : f.val_off + f.val_len]
    return out


def widen_scaled_fields(model: bytearray) -> tuple[bytearray, list, list, list]:
    """Widen the capacity-scaled varints of blocks 4.1 and 8.1, and 4.1's powers.

    Returns (new model, axis marks, time marks, power marks), each mark (offset in the new
    model, reference value). Blocks 4 and 8 follow battery (1) and road load
    (2), so the patch points there keep their offsets. Checks the marks
    against CHARGE_CURVE / charge_table() so every point is accounted for.
    """
    marks: list = []
    new = _widen_scaled(model, 0, len(model), (), marks)
    axis = [(o, v) for k, o, v in marks if k == "axis"]
    times = [(o, v) for k, o, v in marks if k == "time"]
    powers = [(o, v) for k, o, v in marks if k == "power"]
    assert [v for _, v in powers] == [p for _, p in CHARGE_CURVE], "4.1 power mismatch"
    want_axis = [e for e, _ in CHARGE_CURVE]
    want_time = []
    for c in CHARGERS_W:
        for e, s in charge_table(c):
            want_axis.append(e)
            want_time.append(s)
    assert [v for _, v in axis] == want_axis, "4.1/8.1 energy axis mismatch"
    assert [v for _, v in times] == want_time, "8.1 seconds mismatch"
    top_old = parse_fields(model, 0, len(model))
    top_new = parse_fields(new, 0, len(new))
    for num in (1, 2):
        assert top_old[num].tag_off == top_new[num].tag_off
        assert top_old[num].val_len == top_new[num].val_len
    limit = 1 << (7 * SCALE_WIDTH)
    kmax = SCALE_MAX_CAPACITY_WH / CAPACITY_WH
    assert max(want_axis + want_time) * kmax < limit, "SCALE_WIDTH too small"
    # learned charge curves: powers up to CHARGE_SCALE_MAX x, seconds for a curve down to
    # CHARGE_SCALE_MIN x (slower: longer), at the largest pack
    assert max(p for _, p in CHARGE_CURVE) * CHARGE_SCALE_MAX < limit, "SCALE_WIDTH too small for powers"
    assert max(want_time) * kmax / CHARGE_SCALE_MIN < limit, "SCALE_WIDTH too small for learned seconds"
    return new, axis, times, powers


def protoc_decode(model: bytes) -> str:
    r = subprocess.run(
        ["protoc", "-I", str(PROTO.parent), "--decode=vem.VehicleEnergyModel", PROTO.name],
        input=model,
        capture_output=True,
    )
    assert r.returncode == 0, r.stderr.decode()
    return r.stdout.decode()


def java_ints(name: str, vals: list[int], comment: str) -> str:
    """A static final int[] declaration, wrapped at ~100 columns."""
    lines, cur = [], ""
    for v in vals:
        item = f"{v}, "
        if len(cur) + len(item) > 88:
            lines.append(cur.rstrip())
            cur = ""
        cur += item
    lines.append(cur.rstrip().rstrip(","))
    body = "\n".join("        " + ln for ln in lines)
    return f"    // {comment}\n    static final int[] {name} = {{\n{body}\n    }};\n"


def verify(model: bytes, canonical: bytes) -> None:
    top = parse_fields(model, 0, len(model))
    batt = top[1]
    bf = parse_fields(model, batt.val_off, batt.val_off + batt.val_len)
    vals = {}
    for num in (2, 3, 4):
        q = parse_fields(model, bf[num].val_off, bf[num].val_off + bf[num].val_len)[1]
        vals[num] = read_varint(model, q.val_off)[0]
    assert vals == {2: MASS_KG, 3: PLACEHOLDER_WH, 4: CAPACITY_WH}, vals
    # protoc must accept the widened result and see exactly the values of the
    # canonical encoding (i.e. unchanged at k = 1)
    txt = protoc_decode(model)
    assert txt == protoc_decode(canonical), "widened model decodes differently"
    for want in (f"value: {MASS_KG}", f"value: {PLACEHOLDER_WH}",
                 f"max_charging_rate_w: {MAX_CHARGING_RATE_W}", "hvac_status: 0",
                 f"value: {CAPACITY_WH}", "value: 196", "value: 0.493"):
        assert want in txt, want


def main() -> int:
    import base64

    text = gen_text()
    OUT_TXT.write_text(text)
    r = subprocess.run(
        ["protoc", "-I", str(PROTO.parent), "--encode=vem.VehicleEnergyModel", PROTO.name],
        input=text.encode(),
        capture_output=True,
    )
    if r.returncode != 0:
        print(r.stderr.decode())
        return 1
    canonical = bytes(r.stdout)
    model = bytearray(canonical)

    energy_off, cap_off = widen_runtime_fields(model)
    size_battery_only = len(model)
    model, axis_marks, time_marks, power_marks = widen_scaled_fields(model)
    verify(bytes(model), canonical)
    # battery.outside_temp_c (field 7, wire type 5) - float bits patch point
    top = parse_fields(model, 0, len(model))
    batt = top[1]
    bf = parse_fields(model, batt.val_off, batt.val_off + batt.val_len)
    assert bf[7].wire == 5 and bf[7].val_len == 4
    temp_off_in_model = bf[7].val_off
    # battery.hvac_status (field 5, varint, one byte) and battery_temp_c (field 8, float)
    assert bf[5].wire == 0 and bf[5].val_len == 1 and model[bf[5].val_off] == HVAC_PLACEHOLDER
    hvac_off_in_model = bf[5].val_off
    assert bf[8].wire == 5 and bf[8].val_len == 4
    assert struct.unpack("<f", model[bf[8].val_off:bf[8].val_off + 4])[0] == BATT_TEMP_PLACEHOLDER_C
    btemp_off_in_model = bf[8].val_off
    # battery.peak_motor_power_w (field 9): a 3-byte varint for every trim's value
    assert bf[9].wire == 0 and bf[9].val_len == 3
    assert all(16384 <= w < 1 << 21 for w in (MOTOR_RWD_W, MOTOR_AWD_W, MOTOR_SR_W))
    motor_off_in_model = bf[9].val_off
    # road_load.a_n.value (2.1.1, float) - cold road load patch point
    rl = top[2]
    rf = parse_fields(model, rl.val_off, rl.val_off + rl.val_len)
    af = parse_fields(model, rf[1].val_off, rf[1].val_off + rf[1].val_len)
    assert af[1].wire == 5 and af[1].val_len == 4
    a_off_in_model = af[1].val_off
    assert struct.unpack("<f", model[a_off_in_model:a_off_in_model + 4])[0] == ROAD_LOAD[0]
    # road_load.c_n_per_mps2.value (2.3.1, float) - per-model road load patch point
    cf = parse_fields(model, rf[3].val_off, rf[3].val_off + rf[3].val_len)
    assert cf[1].wire == 5 and cf[1].val_len == 4
    c_off_in_model = cf[1].val_off
    assert abs(struct.unpack("<f", model[c_off_in_model:c_off_in_model + 4])[0] - ROAD_LOAD[2]) < 1e-6

    batch = (
        b"\x80\x03"
        + write_varint(23 << 3 | 2)
        + write_varint(len(model))
        + bytes(model)
    )
    hdr = len(batch) - len(model)
    energy_off += hdr
    cap_off += hdr
    temp_off = temp_off_in_model + hdr
    hvac_off = hvac_off_in_model + hdr
    motor_off = motor_off_in_model + hdr
    # the model's length varint (after 80 03 BA 01): the winter add-on is appended at runtime
    assert hdr == 6 and batch[4] & 0x80 and not batch[5] & 0x80, "field 23 length must be a 2-byte varint"
    winter, winter_aux, w_axis, w_time = build_winter()
    assert len(model) + len(winter) < 1 << 14, "model + winter add-on must keep a 2-byte length"
    print(f"winter add-on {len(winter)} bytes (model with it {len(model) + len(winter)})")
    btemp_off = btemp_off_in_model + hdr
    a_off = a_off_in_model + hdr
    c_off = c_off_in_model + hdr
    print(f"model {len(model)} bytes, batch {len(batch)} bytes "
          f"(model {size_battery_only} before widening the 4.1/8.1 varints); "
          f"offsets: energy@{energy_off} capacity@{cap_off} temp@{temp_off} "
          f"hvac@{hvac_off} packTemp@{btemp_off} "
          f"roadA@{a_off} roadC@{c_off}; {len(axis_marks)} energy-axis + {len(time_marks)} "
          f"seconds varints scaled at runtime")
    scale_java = (
        java_ints("AXIS_OFFSETS", [o + hdr for o, _ in axis_marks],
                  "4.1 + 8.1 energy_wh varints (SCALE_WIDTH bytes), x k")
        + java_ints("AXIS_WH", [v for _, v in axis_marks],
                    "their values for the reference pack (CAPACITY_WH)")
        + java_ints("TIME_OFFSETS", [o + hdr for o, _ in time_marks],
                    "8.1 seconds varints (SCALE_WIDTH bytes)")
        + java_ints("TIME_S", [v for _, v in time_marks],
                    "their values for the reference pack")
        + java_ints("POWER_OFFSETS", [o + hdr for o, _ in power_marks],
                    "4.1 power_w varints (SCALE_WIDTH bytes), x the learned charge scale")
        + java_ints("CURVE_WH", [e for e, _ in CHARGE_CURVE], "4.1: energy (Wh, reference pack)")
        + java_ints("CURVE_W", [p for _, p in CHARGE_CURVE], "4.1: max charge power there (W, charger side)")
        + "    // 8.1, as charge_table(): rows by charger power, each the seconds to full from\n"
        + "    // HEADROOM_STEPS x GRID_WH below full, integrated in GRID_SLICES slices per cell\n"
        + java_ints("CHARGERS_W", CHARGERS_W, "8.1 rows: charger power (W)")
        + java_ints("HEADROOM_STEPS", HEADROOM_STEPS, "8.1 points: headroom in GRID_WH cells")
        + java_ints("SUPERCHARGERS_W", list(SUPERCHARGERS_W), "Tesla rows: flat SUPERCHARGER_FLAT_W (boost)")
        + f"    static final int GRID_WH = {GRID_WH};\n"
        + f"    static final int GRID_SLICES = {GRID_SLICES};\n"
        + f"    static final int SUPERCHARGER_FLAT_W = {SUPERCHARGER_FLAT_W};\n"
        + f"    static final int SUPERCHARGER_FLAT_TO_WH = {SUPERCHARGER_FLAT_TO_WH};\n"
        + f"    static final double CHARGE_ETA = {CHARGE_ETA!r};\n"
        + f"    static final double AC_ETA = {AC_ETA!r};\n"
        + f"    static final int AC_MAX_W = {AC_MAX_W};\n"
        + f"    static final float CHARGE_SCALE_MIN = {CHARGE_SCALE_MIN!r}f;\n"
        + f"    static final float CHARGE_SCALE_MAX = {CHARGE_SCALE_MAX!r}f;\n"
        + "    // the winter add-on (blocks 6, 8.2, 10; setting winter_model): appended to the model\n"
        + f"    static final int WINTER_AUX_OFFSET = {winter_aux};  // aux_drain_at_time[0].drain_w (SCALE_WIDTH)\n"
        + java_ints("WINTER_AXIS_OFFSETS", [o for o, _ in w_axis], "8.2 energy_wh varints in the add-on, x k")
        + java_ints("WINTER_AXIS_WH", [v for _, v in w_axis], "their reference values")
        + java_ints("WINTER_TIME_OFFSETS", [o for o, _ in w_time], "8.2 seconds varints in the add-on, x k")
        + java_ints("WINTER_TIME_S", [v for _, v in w_time], "their reference values")
        + "    static final String WINTER_B64 =\n"
        + "\n".join(('        "' if i == 0 else '        + "') + base64.b64encode(winter).decode()[j:j + 100] + '"'
                    for i, j in enumerate(range(0, len(base64.b64encode(winter)), 100))) + ";\n"
    )
    model_rev = hashlib.sha1(batch).hexdigest()[:8]
    cold_t = ", ".join(f"{t}f" for t, _ in COLD_DELTA_A)
    cold_a = ", ".join(f"{a}f" for _, a in COLD_DELTA_A)
    car_p = ", ".join(f'"{p}"' for p, _, _ in CAR_ROAD_LOAD)
    car_a = ", ".join(f"{a}f" for _, a, _ in CAR_ROAD_LOAD)
    car_c = ", ".join(f"{c}f" for _, _, c in CAR_ROAD_LOAD)

    OUT_MODEL.write_bytes(bytes(model))
    OUT_BATCH.write_bytes(batch)

    b64 = base64.b64encode(batch).decode()
    lines = [b64[i : i + 100] for i in range(0, len(b64), 100)]
    concat = "\n".join(f'        + "{line}"' for line in lines[1:])
    OUT_JAVA.parent.mkdir(parents=True, exist_ok=True)
    OUT_JAVA.write_text(
        "// GENERATED by tools/build_ioniq5_model.py - do not edit.\n"
        "package com.google.android.projection.protocol;\n\n"
        "/** SensorBatch(23) Ioniq 5 model: warm-pack (preconditioned) curve,\n"
        " *  runtime-patchable energy, capacity and outside temperature. */\n"
        "final class EvModelTemplate {\n"
        "    static final int CAPACITY_WH = %d;\n"
        "    static final int CAPACITY_OFFSET = %d;\n"
        "    static final int CAPACITY_WIDTH = %d;\n"
        "    static final int ENERGY_OFFSET = %d;\n"
        "    static final int ENERGY_WIDTH = %d;\n"
        "    static final int ENERGY_PLACEHOLDER_WH = %d;\n"
        "    static final int TEMP_OFFSET = %d;  // outside_temp_c float bits\n"
        "    static final int HVAC_OFFSET = %d;  // hvac_status, one varint byte: 0 unknown, 1 off, 2 on\n"
        "    static final int BATT_TEMP_OFFSET = %d;  // battery_temp_c float bits\n"
        "    static final float BATT_TEMP_PLACEHOLDER_C = %rf;\n"
        "    static final int MOTOR_OFFSET = %d;  // peak_motor_power_w, 3-byte varint\n"
        "    static final int MOTOR_RWD_W = %d, MOTOR_AWD_W = %d, MOTOR_SR_W = %d;\n"
        "    // the model's length varint (2 bytes): the winter add-on is appended at runtime\n"
        "    static final int LENGTH_OFFSET = 4;\n"
        "    static final String MODEL_REV = \"%s\";  // sha1 of the batch, short\n"
        "    static final int ROAD_A_OFFSET = %d;  // road_load.a_n float bits\n"
        "    static final float ROAD_A_N = %rf;\n"
        "    static final int ROAD_C_OFFSET = %d;  // road_load.c_n_per_mps2 float bits\n"
        "    static final float ROAD_C_N = %rf;\n"
        "    // road load per model: product id prefix, A (N), C (N/(m/s)^2)\n"
        "    static final String[] CAR_PREFIX = {%s};\n"
        "    static final float[] CAR_ROAD_A_N = {%s};\n"
        "    static final float[] CAR_ROAD_C_N = {%s};\n"
        "    // drivetrain loss (3.7): spin W + W per m/s, plus a fraction of wheel power\n"
        "    static final float DL_SPIN_W = %rf;\n"
        "    static final float DL_SPIN_W_PER_MPS = %rf;\n"
        "    static final float DL_FRACTION = %rf;\n"
        "    // display SOC (%%) where the line energy vs display SOC would reach 0;\n"
        "    // the offset fades to 0 below ENERGY_ZERO_RAMP_PCT (energy, %% of capacity)\n"
        "    static final float ENERGY_ZERO_PCT = %rf;\n"
        "    static final float ENERGY_ZERO_RAMP_PCT = %rf;\n"
        "    // extra road load A vs outside temp (C), linear between, clamped\n"
        "    static final float[] COLD_TEMPS_C = {%s};\n"
        "    static final float[] COLD_DELTA_A_N = {%s};\n"
        "    // Capacity scaling (EvModelSender.scaleTemplate): 4.1/8.1 are\n"
        "    // defined for CAPACITY_WH; energy axes and charge seconds are\n"
        "    // multiplied by k = capacity / CAPACITY_WH at runtime.\n"
        "    static final int SCALE_WIDTH = %d;\n"
        "%s"
        '    static final String TEMPLATE_B64 =\n'
        '        "%s"\n'
        "%s;\n\n"
        "    private EvModelTemplate() {}\n"
        "}\n"
        % (CAPACITY_WH, cap_off, CAPACITY_WIDTH, energy_off, ENERGY_WIDTH,
           PLACEHOLDER_WH, temp_off, hvac_off, btemp_off, BATT_TEMP_PLACEHOLDER_C,
           motor_off, MOTOR_RWD_W, MOTOR_AWD_W, MOTOR_SR_W, model_rev, a_off, ROAD_LOAD[0], c_off, ROAD_LOAD[2],
           car_p, car_a, car_c, DL_SPIN_W, DL_SPIN_W_PER_MPS, DL_FRACTION,
           ENERGY_ZERO_PCT, ENERGY_ZERO_RAMP_PCT, cold_t, cold_a,
           SCALE_WIDTH, scale_java, lines[0], concat)
    )
    print(f"wrote {OUT_TXT.relative_to(ROOT)}, {OUT_MODEL.relative_to(ROOT)}, "
          f"{OUT_BATCH.relative_to(ROOT)}, {OUT_JAVA.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
