# fake_vehicle.py: a fake ArduCopter for GCS testing

`fake_vehicle.py` pretends to be an **ArduCopter 4.5.7 quad** (sysid 1, compid 1) speaking
**MAVLink 2** (pymavlink, `ardupilotmega` dialect). Use it to develop and test the Android
ground station without a flight controller or ArduPilot SITL. It runs a simple 50 Hz kinematic
flight model and implements the MAVLink micro-services a QGroundControl or Mission Planner style
GCS uses.

It is a protocol-level stand-in, not a physics simulator. When behaviour matters
(tuning, EKF, failsafes in detail), use real SITL (see the end of this file).

## Quick start

```powershell
pip install pymavlink pytest           # pymavlink 2.4.x; Python 3.8+
python tools/fake_vehicle.py           # tcpin:0.0.0.0:5760 + udpout:127.0.0.1:14550
python tools/fake_vehicle.py --speedup 5 --rtk -v
python tools/fake_vehicle.py --link tcpin:0.0.0.0:5760 --link udpin:0.0.0.0:14560
python -m pytest tools/tests -q        # end-to-end tests, about 25 s
```

Ctrl-C (or Ctrl-Break, or SIGTERM) shuts down cleanly. The console logs connections, every
command with its result, mode changes, arming, STATUSTEXTs, uploads and downloads. Add `-v` to
log every received message.

| Option | Meaning |
|---|---|
| `--link SPEC` | Repeatable. `tcpin:HOST:PORT` (any number of TCP clients; disconnect and reconnect are fine), `udpin:HOST:PORT` (replies to each peer that has sent something; `udp:` is an alias), `udpout:HOST:PORT` (sends to a fixed address and reads replies on the same socket). Giving any `--link` replaces the defaults. |
| `--home LAT,LON,ALT[,HDG]` | Start/home position, altitude in m AMSL. Default is ArduPilot SITL CMAC: `-35.363261,149.165230,584,353`. |
| `--speedup N` | Scales simulation time: flight, timers, calibration durations. Telemetry rates and protocol timeouts stay in wall-clock time. |
| `--rtk` | GPS reports fix 6 (RTK fixed) with eph 10 instead of fix 3 with eph 80. |
| `--param-drop F` | Randomly drops the fraction F of PARAM_VALUEs while streaming a PARAM_REQUEST_LIST, to exercise GCS retry logic. |
| `--param-file FILE` | JSON file for persisted parameter changes. The default is `tools/fake_vehicle_params.json` (git-ignored); `none` disables persistence. `--reset-params` deletes the file first. |
| `--battery PCT` | Initial battery charge, for example `--battery 22` to reach the low-battery failsafe quickly. |
| `--seed N` | Fixed random seed for repeatable runs. |

## Connecting a GCS

**Android emulator, TCP (simplest).** The emulator reaches the host at `10.0.2.2`, so set the
app to TCP `10.0.2.2:5760`. Several clients can be connected at once, for example the app and
Mission Planner.

**Android emulator, UDP.** The sim's default `udpout:127.0.0.1:14550` sends to host port 14550.
Forward that port into the emulator:

```powershell
adb emu redir add udp:14550:14550
# or: telnet localhost 5554, then "auth <token from %USERPROFILE%\.emulator_console_auth_token>",
#     then "redir add udp:14550:14550"
```

The app listens on UDP 14550 and replies over the same mapping. While the redirect exists it
owns host port 14550, so a PC GCS can't listen there at the same time. In that case give the
PC GCS its own stream, for example `--link udpout:127.0.0.1:14551`, or use TCP.

**Physical phone on the same Wi-Fi.** Either point the app at TCP `<pc-ip>:5760` (allow port
5760 through the Windows firewall), or push UDP to the phone with
`--link udpout:<phone-ip>:14550`.

**Mission Planner or QGroundControl on the PC.** Both listen on UDP 14550 by default, which is
what the default `udpout:127.0.0.1:14550` feeds. You can also connect them over TCP to
`127.0.0.1:5760`. Their parameter, mission, log and calibration screens, and Mission Planner's
"Fly To Here", use the protocols described below. These were checked with pymavlink, not with
the GCS applications themselves.

## What is simulated

**Identity.** HEARTBEAT reports MAV_TYPE_QUADROTOR / MAV_AUTOPILOT_ARDUPILOTMEGA, with
`custom_mode` set to the ArduCopter mode number. `base_mode` is computed the way ArduCopter
does: 81 when disarmed, 89 in position-controlled modes, plus 128 when armed (209 or 217).
System status is STANDBY, ACTIVE, CALIBRATING, or CRITICAL during a failsafe. All ArduCopter
modes 0-28 are known. AUTOROTATE is heli-only and refused. FOLLOW fails because
FOLL_ENABLE is 0, and FLOWHOLD fails because there is no optical flow sensor. AUTOPILOT_VERSION
reports 4.5.7 official (`0x040507FF`), a CubeOrange board, and capabilities MISSION_INT,
PARAM_FLOAT, COMMAND_INT, SET_POSITION_TARGET_*, MAVLINK2, FENCE, RALLY,
COMPASS_CALIBRATION and FLIGHT_TERMINATION. FTP is deliberately not advertised.

**Boot.** A banner of STATUSTEXTs is sent (`ArduCopter V4.5.7 (…)`, ChibiOS, board, frame), and
again on PARAM_REQUEST_LIST. EKF messages follow, and home and the EKF origin become valid
about **3 s of sim time** after boot, as with real hardware. Until then, arming fails with
`PreArm: AHRS: waiting for home`, position modes are refused, and HOME_POSITION is not sent.

**Telemetry.** Each link has its own rates, which REQUEST_DATA_STREAM (ArduPilot SRx groups)
and MAV_CMD_SET_MESSAGE_INTERVAL / GET_MESSAGE_INTERVAL change. Default rates:

| Message | Rate | Message | Rate |
|---|---|---|---|
| HEARTBEAT | 1 Hz | RC_CHANNELS | 5 Hz |
| SYS_STATUS | 2 Hz | SERVO_OUTPUT_RAW | 2 Hz |
| GPS_RAW_INT | 5 Hz | MISSION_CURRENT | 1 Hz |
| GLOBAL_POSITION_INT | 10 Hz | NAV_CONTROLLER_OUTPUT | 2 Hz |
| ATTITUDE | 10 Hz | SYSTEM_TIME | 1 Hz |
| VFR_HUD | 5 Hz | EXTENDED_SYS_STATE | 1 Hz |
| BATTERY_STATUS | 1 Hz | POWER_STATUS, MEMINFO | 1 Hz |
| HOME_POSITION | 0.2 Hz, on change and on request | RAW_IMU, SCALED_PRESSURE | 2 Hz |
| VIBRATION | 2 Hz | EKF_STATUS_REPORT | 1 Hz |

Details:

- **Battery:** a 4S 5000 mAh LiPo with open-circuit-voltage curve, internal-resistance sag,
  current proportional to throttle^1.5, and per-cell voltages.
- **Vibration:** about 5-15 m/s/s in flight and near zero on the ground; clipping counters
  stay at 0.
- **EKF flags:** attitude, velocity and position are good once the EKF is ready; variances
  stay below 0.3.
- **RC_CHANNELS:** 8 channels around 1500, throttle 1000 on the ground and 1500 in flight;
  RC overrides are reflected.

**Commands.** COMMAND_LONG and COMMAND_INT are always answered with a COMMAND_ACK carrying the
command id.

- **Flight:**
  - ARM_DISARM: refused in AUTO, LAND, RTL and other non-armable modes unless forced with
    param2 = 21196 (2989 also works). Disarming while airborne needs force.
  - NAV_TAKEOFF: works in GUIDED, LOITER, POSHOLD and ALT_HOLD (as ArduCopter allows).
  - NAV_LAND, NAV_RETURN_TO_LAUNCH, DO_SET_MODE, MISSION_START, DO_REPOSITION,
    DO_CHANGE_SPEED, DO_SET_HOME, CONDITION_YAW (with direction and relative options),
    DO_PAUSE_CONTINUE, DO_SET_MISSION_CURRENT, DO_SET_ROI*.
- **Information:** REQUEST_MESSAGE, REQUEST_AUTOPILOT_CAPABILITIES, GET_HOME_POSITION.
- **Vehicle:**
  - PREFLIGHT_REBOOT_SHUTDOWN: ACKs, goes completely silent for 3 s, then re-boots (new
    sequence numbers, banner, STAT_BOOTCNT+1). Refused while armed.
  - PREFLIGHT_STORAGE param reset, DO_MOTOR_TEST (shows in SERVO_OUTPUT_RAW),
    DO_FLIGHTTERMINATION, DO_SEND_BANNER.
  - DO_SET_SERVO, DO_SET_RELAY, DO_AUX_FUNCTION and DO_FENCE_ENABLE are accepted as no-ops.
- **Unknown commands** return `MAV_RESULT_UNSUPPORTED`.

Also handled:

- SET_MODE (msg 11).
- SET_POSITION_TARGET_GLOBAL_INT and SET_POSITION_TARGET_LOCAL_NED in GUIDED: position,
  velocity, yaw and yaw_rate. Frames: LOCAL_NED, LOCAL_OFFSET_NED, BODY_NED, BODY_OFFSET_NED;
  body-frame velocities are rotated by the current heading. Velocity commands time out after
  GUID_TIMEOUT (3 s).
- MANUAL_CONTROL and RC_CHANNELS_OVERRIDE, which actually fly the vehicle in LOITER, ALT_HOLD,
  STABILIZE and similar modes. Raising the throttle takes off.
- TIMESYNC.

**Calibration.**

- **Gyro** (p1=1), **baro** (p3=1), **level** (p5=2) and **simple accel** (p5=4) are each
  answered with an ACK plus STATUSTEXTs, and the resulting parameters are updated.
- **6-position accel cal** (p5=1): after the ACK, the vehicle sends COMMAND_LONG
  `MAV_CMD_ACCELCAL_VEHICLE_POS` (42429) to the GCS with param1 = 1..6 (LEVEL, LEFT, RIGHT,
  NOSEDOWN, NOSEUP, BACK), together with `Place vehicle level and press any key.` The prompt
  repeats every 2 s. The GCS confirms with COMMAND_LONG 42429 carrying the same param1, or with
  Mission Planner's legacy COMMAND_ACK. After the sixth position the vehicle sends position
  `ACCELCAL_VEHICLE_POS_SUCCESS` and `Calibration successful`. Sending PREFLIGHT_CALIBRATION
  with all zeros cancels.
- **Compass:** DO_START_MAG_CAL (42424) produces MAG_CAL_PROGRESS for compass 0, with
  completion_pct rising over about 10 s of sim time, then MAG_CAL_REPORT (MAG_CAL_SUCCESS,
  fitness about 8). Without autosave (p3=0) the report repeats until DO_ACCEPT_MAG_CAL (42425)
  or DO_CANCEL_MAG_CAL (42426) arrives.

**Parameters.** 667 ArduCopter 4.5 parameters with ArduPilot's real wire types
(INT8, INT16, INT32 or REAL32). They cover frame, ATC_*, PSC_*, WPNAV_*, INS_* (including the
harmonic notch), EK3_*, COMPASS_*, GPS_*, BATT_*, MOT_*, SERIALn_*, SR0_ and SR1_, FENCE_*,
FLTMODE1-6, RC1-8_*, SERVO1-8_*, LOG_*, STAT_* and more.

- PARAM_REQUEST_LIST streams them at about 600/s with correct `param_count` and `param_index`;
  `--param-drop` applies here.
- PARAM_REQUEST_READ works by name or by index.
- PARAM_SET coerces the value to the stored type (rounded and clamped, as ArduPilot does) and
  broadcasts the resulting PARAM_VALUE. Unknown names are ignored.
- Changes persist to the JSON file. Changing SYSID_THISMAV does not change the sysid.

**Missions.** The full mission micro-service is implemented for mission (0), fence (1) and
rally (2) lists, each stored separately.

- **Upload:** MISSION_COUNT, then MISSION_REQUEST_INT for each item, then MISSION_ACK.
  Requests are re-sent after 1.5 s and the upload is abandoned after 5 tries. Legacy
  MISSION_ITEM is accepted.
- **Download:** MISSION_REQUEST_LIST, then MISSION_COUNT. Both MISSION_REQUEST_INT and
  legacy MISSION_REQUEST are answered with MISSION_ITEM_INT.
- Also supported: MISSION_CLEAR_ALL, MISSION_SET_CURRENT, MISSION_CURRENT (with total,
  mission_state and mission_mode), MISSION_ITEM_REACHED, and Mission Planner's guided
  "Fly To Here" (MISSION_ITEM with current = 2).
- ArduPilot convention: **seq 0 is home**, and a download returns the current home as item 0.

**Flight model.**

- **Speeds:** takeoff climbs at WPNAV_SPEED_UP (2.5 m/s). Horizontal flight uses WPNAV_SPEED
  (5 m/s) with WPNAV_ACCEL limits.
- **AUTO:** runs NAV_WAYPOINT (with hold time and acceptance radius), NAV_TAKEOFF,
  NAV_LOITER_TIME, NAV_LOITER_UNLIM, NAV_LOITER_TURNS, NAV_RETURN_TO_LAUNCH, NAV_LAND,
  NAV_DELAY, DO_CHANGE_SPEED, DO_JUMP (counted or infinite), DO_SET_HOME, CONDITION_YAW and
  DO_SET_ROI. Supported frames are GLOBAL(_INT), GLOBAL_RELATIVE_ALT(_INT) and TERRAIN (flat
  ground).
- **AUTO messages:** each item produces `Mission: N WP`, `Reached command #N` and
  MISSION_ITEM_REACHED.
- **RTL:** climbs to RTL_ALT, flies home, loiters for RTL_LOIT_TIME, then lands and disarms.
- **LAND:** descends at WPNAV_SPEED_DN above LAND_ALT_LOW (10 m) and at LAND_SPEED below
  it. The vehicle disarms 1 s after touchdown.
- **Position and drift:** LOITER, POSHOLD and BRAKE hold position. CIRCLE flies
  CIRCLE_RADIUS at CIRCLE_RATE. ALT_HOLD and STABILIZE drift slowly with the wind.
- **Attitude:** roll and pitch follow from acceleration and drag; yaw turns toward the
  direction of travel (WP_YAW_BEHAVIOR); small noise is added. Hover throttle is about 0.35
  (MOT_THST_HOVER).
- **Auto-disarm:** the vehicle disarms after DISARM_DELAY (10 s) on the ground.
- **Failsafes:** when the battery stays below BATT_LOW_VOLT or BATT_CRT_VOLT for
  BATT_LOW_TIMER, the vehicle sends `Battery 1 is low …` and performs BATT_FS_LOW_ACT
  (default 2 = RTL) or BATT_FS_CRT_ACT. The GCS heartbeat failsafe also exists, but
  FS_GCS_ENABLE is 0 by default.

**DataFlash logs.**

- LOG_REQUEST_LIST returns LOG_ENTRY for 3 synthetic logs (ids 1-3, about 52, 118 and 196 kB,
  dated over the last few days). **Every armed flight is recorded as a new log** when the
  vehicle disarms.
- LOG_REQUEST_DATA (ofs, count; 0xFFFFFFFF means to the end) streams 90-byte LOG_DATA chunks.
  LOG_REQUEST_END and LOG_ERASE are supported.
- The bytes are a real DataFlash `.bin` (FMT, PARM, MSG, MODE, ATT, CTUN, GPS, POS, BAT and
  VIBE records), so Mission Planner, MAVExplorer and pymavlink can open them.

## Things to know (deliberate ArduPilot behaviours)

- **`--speedup` makes timers expire faster.** At `--speedup 10`, the 10 s DISARM_DELAY elapses
  in 1 s of wall time, so arm and take off promptly, or set DISARM_DELAY to 0.
- **The 6-position accel-cal success code is `16777215`** (`ACCELCAL_VEHICLE_POS_SUCCESS`
  in the ardupilotmega dialect), and failure is `16777216`. It is not 16. Compare against the
  dialect enum.
- **SET_MODE (msg 11) is acked with COMMAND_ACK whose `command` field is 11**, as ArduPilot
  does.
- **Outside GUIDED, DO_REPOSITION needs param2 bit 0 set**
  (`MAV_DO_REPOSITION_FLAGS_CHANGE_MODE`), otherwise the result is DENIED. QGC sets this bit.
- **Arming refusals return `MAV_RESULT_DENIED`** together with a `PreArm: …` STATUSTEXT.
  Real ArduPilot returns `MAV_RESULT_FAILED`, so treat any non-ACCEPTED result as a refusal.
- **Takeoff requires** armed, landed, and a mode that supports user takeoff; otherwise the
  result is FAILED. In GUIDED, position targets are ignored while the vehicle is landed.
- **REQUEST_MESSAGE for a message the vehicle does not provide returns FAILED.** That
  includes PROTOCOL_VERSION and COMPONENT_METADATA, which QGC asks for.

## Using it from Python (in-process)

```python
import sys; sys.path.insert(0, 'tools')
from fakevehicle import FakeVehicle, SimConfig
sim = FakeVehicle(SimConfig(links=['tcpin:127.0.0.1:0'], speedup=20, param_file=None)).start()
port = sim.links[0].port      # actual port when 0 was requested
...
sim.stop()
```

`tools/tests/test_fake_vehicle.py` shows full GCS-side flows with pymavlink (sysid 255,
compid 190): parameter download with drops and recovery, mission upload and download, GUIDED
takeoff, AUTO missions, RTL, accel and compass calibration, log download, reboot, and stream
rate control.

Layout: `fake_vehicle.py` (CLI entry point) and `fakevehicle/`, which contains `vehicle.py`
(event loop, protocols, telemetry), `flight.py` (modes, AUTO, battery), `missions.py`,
`params.py` (parameter table and persistence), `links.py` (TCP and UDP transports) and
`dataflash.py` (logs).

## Using real ArduPilot SITL instead

For a real autopilot stack, run SITL under WSL:

```bash
# in WSL (ArduPilot checkout with the build environment installed)
sim_vehicle.py -v ArduCopter --out=udp:<phone-ip>:14550          # phone on Wi-Fi
sim_vehicle.py -v ArduCopter --out=udp:<windows-host-ip>:14550   # then use the adb redir above
```

SITL also listens on TCP 5760 inside WSL. On recent WSL versions that port is reachable from
Windows at `localhost:5760`, so the emulator can use `10.0.2.2:5760` in the same way.

# radio_sim.py: a simulated telemetry link

`radio_sim.py` sits between a vehicle (SITL or `fake_vehicle.py`) and the app and makes the link
behave like real hardware instead of a perfect TCP socket. It needs pymavlink only for the SiK
`RADIO_STATUS` reports.

```powershell
python tools/radio_sim.py --vehicle tcp:127.0.0.1:5762 --gcs tcpin:0.0.0.0:5770 --profile sik --control 127.0.0.1:5799
```

| Profile | Models | Throughput | Latency | Loss | Other |
|---|---|---|---|---|---|
| `sik` | SiK 433/915 MHz radio at 57600 baud, close range | ~5.7 KB/s shared by both directions | 30–55 ms | 1 %, in bursts | bit errors, 2 KB buffer that overflows, RADIO_STATUS with RSSI and buffer level |
| `sik-range` | the same radio near the edge of its range | same | 60–140 ms | 8 %, in bursts | more bit errors, low RSSI |
| `wifi` | ESP8266/ESP32 MAVLink bridge | UART-limited (921600) | 6–26 ms | 1 % | datagram-sized frames |
| `bt` | HC-05/HC-06 Bluetooth SPP at 57600 | ~5.7 KB/s | 25–65 ms | none | small frames |
| `perfect` | plain proxy | unlimited | 0 | 0 | — |

Endpoints for `--vehicle` and `--gcs`: `tcp:HOST:PORT` (connect, reconnects when the vehicle
restarts), `tcpin:HOST:PORT` (listen), `udpin:HOST:PORT`, `udpout:HOST:PORT` (for example
`udpout:<phone-ip>:14550`, the way a WiFi bridge pushes telemetry to a phone).

The control port takes one command per line and answers with one JSON line:
`cut SECONDS` (silent dropout in both directions: flying behind a hill, radio unplugged),
`profile NAME`, `set KEY VALUE` (for example `set loss 0.2`) and `stats`.

Like a real SiK radio it injects `RADIO_STATUS` (sysid 51, compid 68) on both sides once a
second. The copy sent to the vehicle carries the air radio's transmit-buffer level, which drives
ArduPilot's adaptive flow control: streams slow down until they fit the radio. The `sik` and
`wifi` profiles pack whole MAVLink packets into each radio frame (SiK `MAVLINK=1`, the default),
so a lost frame loses whole messages and `RADIO_STATUS` never lands in the middle of one; `bt`
is a transparent byte stream like an HC-05.

## Hardware-like SITL

`tools/sitl/hardware_like.parm` adds Pixhawk 2.4.8-like behaviour to ArduPilot SITL: serial
ports limited to their real baud rate (`SIM_BAUDLIMIT_EN`, TELEM1 at 57600), a 5 Hz u-blox-class
GPS with latency and noise, baro/IMU/compass noise and a light gusty breeze. Load it after
ArduPilot's `copter.parm`:

```powershell
.\ArduCopter.elf --model quad --home "-35.363261,149.165230,584,353" --speedup 3 --defaults copter.parm,hardware_like.parm --serial0 udpclient:127.0.0.1:14599
```

Note that `Get-Process ArduCopter` does not find the simulator on Windows (its process name is
`ArduCopter.elf`); stop it by port owner or by id.
