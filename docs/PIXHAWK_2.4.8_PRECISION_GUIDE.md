# Pixhawk 2.4.8 → precise, stable, high-flying ArduCopter

How to get Cube-like flight quality out of a Pixhawk 2.4.8 with ArduPilot, plus the cheap add-ons
that make the biggest difference. Every parameter mentioned here can be set from the app
(**Setup → Tuning / Failsafe**, or **Params**). The ready-made file
[`params/pixhawk248_precision_baseline.param`](params/pixhawk248_precision_baseline.param)
contains the board-level values.

> Nothing in this guide was flight-tested on your airframe. Do every first flight in an open
> area, props-off bench tests first, RC transmitter in hand, and a mode switch set to
> LOITER/ALT_HOLD/RTL.

---

## 1. What you can and can't fix

| Cube Orange has | Pixhawk 2.4.8 has | Fix |
|---|---|---|
| 3 IMUs, 2 on a vibration-isolated board | 2 IMUs (MPU6000 + LSM303D/L3GD20), hard-mounted | Good external damping mount + balanced props (§3.1) |
| IMU heater (constant temperature) | No heater | Offline IMU temperature calibration (§4.4) |
| STM32H743 (fast, lots of RAM) | STM32F427 (~3× slower) | EKF3 only, 400 Hz loop, no extra features (§4.1) |
| 2 MB flash | Often only 1 MB usable on clones | Use the right firmware target (§2) |
| Clean redundant power | Basic power module | Good power module + separate BEC (§3.4) |
| Better internal compass placement | Internal compass sits next to noisy electronics | External GPS/compass on a mast; disable internal (§3.2) |

**Position accuracy comes from the GPS, not the flight controller.** A Cube with a normal GPS
holds ±1–2 m; a Pixhawk 2.4.8 with RTK holds ±2–5 cm. That's the main upgrade (§3.3).

---

## 2. Check your board first (clones vary)

1. Connect with the app (USB) → **Setup → Summary**. Note the firmware version and the sensor list.
   Both gyros and accelerometers should be green.
2. **Tools → Messages** after boot: look for the board/flash line. If the board only boots the
   `Pixhawk1-1M` firmware, it has the 1 MB flash erratum. That still flies fine but drops
   features (scripting, some drivers).
3. Flash the latest **ArduCopter stable** from Mission Planner/QGC (firmware upload isn't in
   this app yet): target `Pixhawk1` (2 MB) or `Pixhawk1-1M`.
4. **Setup → Health** on the bench, motors off: vibration should read ~0, EKF variances < 0.1.
   A second IMU that reads much noisier than the first is common on clones. If one IMU is
   faulty, disable it with `INS_ENABLE_MASK` (e.g. `1` = IMU1 only) rather than flying with it.

---

## 3. Cheap hardware that matters (in order of payoff)

Prices are rough USD street prices.

### 3.1 Vibration isolation — **$5–15, biggest single win**
- Mount the Pixhawk on a 4-ball silicone damper plate or thick gel pads, with no stiff cables
  pulling on it. Use soft, loose wiring.
- Balance the props and motors. Replace any bent prop.
- Target in **Setup → Health**: VIBE X/Y/Z **< 15 m/s²** (good), never > 30, **clipping = 0**.

### 3.2 External GNSS + compass on a mast — **$25–45**
- u-blox **M10** or **M9N** module with a built-in compass (e.g. Matek M10Q-5883, Holybro M10).
  These track 4 constellations, so you get more satellites and lower HDOP than the old M8N.
- Mount it 10–15 cm above the frame on a mast, away from the battery and ESC wires, arrow
  pointing forward.
- Parameters: disable the internal compass (`COMPASS_USEx` = 0 for the internal one; it's
  usually the one with `COMPASS_EXTERNx` = 0). Run compass calibration and `COMPASS_MOT`
  (CompassMot) from Mission Planner.
- `GPS_GNSS_MODE`: leave 0 (auto) for M10, or pick GPS+Galileo+BeiDou explicitly.

### 3.3 RTK GNSS for centimetre precision — **$150–300 per receiver**
- Options: u-blox **ZED-F9P** boards (ArduSimple simpleRTK2B, Holybro H-RTK F9P), or **Unicore
  UM980/UM982** boards (cheaper; UM982 also gives dual-antenna heading).
- Corrections come either from your own base receiver on a tripod, or from an NTRIP/CORS
  caster over the internet.
- They reach the vehicle through Mission Planner/QGC (RTCM injection, not in this app yet), the
  Raspberry Pi companion, or the base radio.
- With two F9Ps (moving baseline) or a UM982, the vehicle gets GPS yaw: no compass interference
  at all. Set `GPS_TYPE`/`GPS_TYPE2` per the ArduPilot "GPS for Yaw" docs and `EK3_SRC1_YAW=2`.
- Set the antenna offsets from the IMU: `GPS_POS1_X/Y/Z` (metres, forward/right/down).

### 3.4 Clean power — **$15–30**
- Use a digital or Hall-effect power module (e.g. Holybro PM02, Matek PM) and calibrate
  voltage and current in Mission Planner.
- Feed the Pixhawk and any companion computer or ESP from a separate 5 V BEC (2–3 A), sharing
  ground. Brown-outs on clone power bricks are a classic cause of "random" crashes.

### 3.5 Rangefinder for precise low-altitude hold and landing — **$25–80**
- Benewake **TF-Luna** (8 m), **TFmini-S** (12 m) or **TF02-Pro** (40 m) on a serial port:
  `SERIALx_PROTOCOL=9`, `RNGFND1_TYPE=20`, `RNGFND1_MAX_CM`, `RNGFND1_ORIENT=25` (down).
- This gives surface tracking, smooth landings and terrain following in missions.

### 3.6 Optical flow (GPS-denied hover) — **~$20–60**
- Matek 3901-L0X (MSP) or a PMW3901-based board. Use it indoors or under bridges.
- Matek 3901-L0X: `SERIALx_PROTOCOL=32`, `FLOW_TYPE=7`, `RNGFND1_TYPE=32`.
  Then set the EKF sources (`EK3_SRC2_*`) for flow and switch with an RC aux switch.

### 3.7 ESC RPM for a perfect notch filter — **cost of BLHeli_32/AM32 ESCs**
- Best: bi-directional DShot on the FMU (AUX) outputs, if a `-bdshot` firmware exists for your
  board on firmware.ardupilot.org. Otherwise wire the ESC telemetry line to a serial port
  (`SERIALx_PROTOCOL=16`).
- Then set `INS_HNTCH_MODE=3` (ESC telemetry) instead of throttle-based.

### 3.8 When to stop upgrading
If you need redundancy, temperature-stable IMUs or more CPU, a **Holybro Pixhawk 6C/6X** or a
**Matek H743** costs far less than a Cube and fixes the hardware limits directly. Everything
above (GPS, RTK, rangefinder, power) moves over to the new board.

---

## 4. Software setup, in order

Each step has a matching place in the app.

| # | Step | Where in the app |
|---|---|---|
| 1 | Frame class/type, motor order and direction (props off) | Params `FRAME_*`, Setup → Motors |
| 2 | Accelerometer 6-position, then level | Setup → Calibration |
| 3 | Compass (external only), then CompassMot in Mission Planner | Setup → Calibration |
| 4 | Radio calibration, flight modes (LOITER / ALT_HOLD / RTL on the switch) | Setup → Radio, Flight modes |
| 5 | Failsafes: RC, battery (low → RTL, critical → LAND), EKF → LAND, fence | Setup → Failsafe |
| 6 | **Pixhawk 2.4.8 baseline** | Setup → Tuning → 1 |
| 7 | **Initial tune** from prop size and battery | Setup → Tuning → 2 |
| 8 | First hover in ALT_HOLD 1–2 min, land, download the log | Tools → Flight logs |
| 9 | FFT → **harmonic notch** | Setup → Tuning → 3 |
| 10 | IMU temperature calibration | §4.4 |
| 11 | **AUTOTUNE** roll+pitch, then yaw | Setup → Tuning → 4 |
| 12 | Altitude controller from learned hover throttle | Setup → Tuning → 5 |
| 13 | Position-hold check in LOITER; adjust `PSC_*`, `LOIT_*` only if needed | Setup → Tuning |

### 4.1 Board baseline (why each value)
- `AHRS_EKF_TYPE=3`, `EK2_ENABLE=0`: run one EKF only. EKF2 + EKF3 together overloads the F427.
- `SCHED_LOOP_RATE=400`: don't raise it on this CPU. Check **Setup → Health → CPU load** stays < 80 %.
- `INS_FAST_SAMPLE=1`: 8 kHz sampling of the MPU6000, which feeds the notch filter better.
- `INS_LOG_BAT_MASK=1`: records raw IMU data so you can run the FFT. Set it back to 0 once tuned.

### 4.2 Initial tune (what the calculator sets)
For an N-inch prop: `INS_GYRO_FILTER ≈ 289 × N^-0.838` (10″ → 42 Hz, 5″ → 75 Hz). The rate-loop
filters are set to half that, the acceleration limits are scaled to prop size, and
`MOT_THST_EXPO`, `MOT_BAT_VOLT_MAX/MIN` and the `BATT_*` failsafe voltages come from cell count
and chemistry.

### 4.3 Harmonic notch
- Hover, then open the log in Mission Planner → **FFT** (IMU batch sampling). Read the main peak
  (e.g. 85 Hz).
- Apply in the app: `INS_HNTCH_MODE=1` (throttle), `REF`=`MOT_THST_HOVER`, `FREQ`=peak,
  `BW`=peak/2, `ATT=40`, `HMNCS=3`.
- Re-fly and check the FFT: the peak should be gone. Gyro noise drops and AUTOTUNE produces
  higher, crisper gains.

### 4.4 IMU temperature calibration (makes up for the missing heater)
1. Set `INS_TCAL1_ENABLE=2` (learn) and `INS_TCAL2_ENABLE=2`, and `INS_TCAL_OPTIONS=0`.
2. Seal the board in a zip bag and put it in a freezer for ~1 hour (cold, ≈ 0 °C).
3. Take it out, power it on via USB, and leave it still while it warms. It learns until it
   reaches `INS_TCALx_TMAX`, then saves and sets `INS_TCALx_ENABLE=1`.
4. Redo the accelerometer calibration afterwards.
   - Alternative: log the warm-up (`LOG_DISARMED=1`) and run ArduPilot's `Tools/scripts/tempcal_IMU.py`.

### 4.5 AUTOTUNE tips
- Calm air, plenty of space, battery > 60 %.
- `AUTOTUNE_AXES=3` first (roll + pitch), then `4` (yaw).
- `AUTOTUNE_AGGR` 0.075–0.1.
- To save: land and disarm **while still in AUTOTUNE**. Switching out before landing discards
  the gains.

---

## 5. Precision position hold

**What to expect:**

| Setup | Hover hold error | Waypoint accuracy |
|---|---|---|
| M8N, internal compass | ±2–4 m, toilet-bowling | 2–5 m |
| M10 on mast, external compass, good vibes | ±0.7–1.5 m | ~1 m |
| RTK fixed (F9P/UM980) | **±2–5 cm** | **< 10 cm** |
| RTK + GPS yaw + rangefinder | cm-level, no compass errors, precise landings | cm-level |

**Checklist before precision missions:**
- Sats ≥ 14, HDOP ≤ 0.9, EKF variances < 0.3 (status bar and **Setup → Health**).
- Fix type "RTK Fixed" if you're relying on RTK. RTK Float is decimetre-level.
- Vibration < 15, clipping 0.
- `WPNAV_RADIUS` small (50–100 cm) for tight corners. Use `WPNAV_SPEED` 300–500 cm/s for survey
  accuracy; slower is more accurate.
- Survey missions (Plan → Survey area): fly lines into and across the wind at 4–6 m/s.

---

## 6. "High flights": altitude, endurance and range

- **Thrust margin.** Air density drops about 10 % per 1000 m. Aim for `MOT_THST_HOVER` ≤ 0.40
  at your take-off site; if it's > 0.5, use bigger or more pitched props or fewer grams. Note
  the hover value after a few flights.
- **Altitude source.**
  - The barometer (default `EK3_SRC1_POSZ=1`) drifts with temperature and gets disturbed by
    prop wash: put open-cell foam over it and shade it from sunlight.
  - With RTK you can use GPS height (`EK3_SRC1_POSZ=3`) for long, high missions.
  - Use a rangefinder for the last 10–40 m near the ground.
- **Limits and failsafes.**
  - Fence: `FENCE_ENABLE=1`, `FENCE_TYPE=3` (altitude + circle), `FENCE_ALT_MAX` at or below
    your legal ceiling (120 m / 400 ft above ground in most countries).
  - Set `RTL_ALT` above the tallest obstacle.
  - Battery failsafe on mAh as well as voltage: `BATT_LOW_MAH` ≈ 25 % of capacity.
- **Endurance.**
  - Li-ion packs (18650/21700) give ~1.5–2× hover time on efficient large-prop frames.
  - Use `BatteryChem.LIION` in the tuning tab so the voltages and failsafes match.
  - Lower `WPNAV_SPEED` to around the frame's best-efficiency speed (usually 5–8 m/s for
    10–15″ quads).
- **Range and telemetry.**
  - Use a SiK radio with a proper antenna mounted vertically, away from carbon.
  - Keep `SERIAL1_BAUD=57` with `SR1_*` rates modest (2–4 Hz) for long range.
  - Long-range WiFi via the Pi is fine to a few hundred metres with directional antennas. Stay
    within your local radio-power rules.
- **Wind at height** is usually stronger than on the ground. Check `ANGLE_MAX` (default 30°)
  leaves headroom, and keep LOITER/RTL speeds achievable against the wind.

---

## 7. Final check before a precision or high flight

- [ ] Vibration < 15 on all axes, clipping 0 (Setup → Health)
- [ ] Notch configured and FFT clean
- [ ] AUTOTUNE done; the vehicle holds attitude crisply in ALT_HOLD with no oscillation
- [ ] EKF variances < 0.3; status bar shows EKF OK
- [ ] GPS: ≥ 14 sats, HDOP ≤ 0.9 (or RTK Fixed)
- [ ] External compass only; CompassMot done; no "compass inconsistent" messages
- [ ] Battery and RC failsafes tested on the ground (switch the transmitter off with props off and watch the mode change)
- [ ] Fence altitude and radius set; RTL altitude clears obstacles
- [ ] Hover throttle ≤ 0.45 at the take-off site
- [ ] Log download works (Tools → Flight logs), so you can analyse every flight
