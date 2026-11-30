# Pixhawk companion (Raspberry Pi)

Companion-computer software for the **Pixhawk_GCS** Android app. It runs on a Raspberry Pi wired to a
Pixhawk 2.4.8 (ArduCopter) and provides:

| Function | Where | Notes |
|---|---|---|
| MAVLink router | serial `/dev/serial0` @ 921600 ⇄ UDP **14550**, TCP **5760**, optional fixed UDP outputs | pure Python, frame-aligned, multiple clients |
| HTTP API | port **8000** (`/api/...`, see [PI_API_SPEC.md](../PI_API_SPEC.md)) | FastAPI + uvicorn, CORS open |
| Camera stream | port **8080** `/stream.mjpeg`, `/snapshot.jpg` | picamera2 → OpenCV → test pattern |
| Person follow | `/api/tracking/*` (start, stop, status) | MobileNet-SSD (HOG fallback); **acts only when armed + GUIDED** |
| WiFi provisioning | `POST /api/wifi`, BLE GATT `0000abcd-…` | NetworkManager (`nmcli`), dry-run off-Pi |

Everything is one process: `python -m companion`.

---

## 1. How it fits together

```
 ANDROID PHONE (Pixhawk_GCS app)          RASPBERRY PI  (python -m companion)                PIXHAWK 2.4.8
 ===============================          =====================================              =============

                                         +--------------------------------------+
 MAVLink GCS  --UDP-->  :14550 --------->|  mavlink_router                      |
   (QGC, app)  <--replies to sender------|   UdpServer  UdpOutput(s)  TcpServer |   raw MAVLink   TELEM2 (SERIAL2)
 MAVLink GCS  <-TCP->  :5760  <--------->|        ^  frames         |  frames   |<--------------->  921600 8N1
                                         |        |                 v           |   /dev/serial0   ArduCopter
                                         |  vehicle.py  (pymavlink parser +     |   GPIO14/15
                                         |   sender, sysid 1 / compid 191,      |
                                         |   1 Hz HEARTBEAT ONBOARD_CONTROLLER) |
                                         |    | VehicleState     ^ COMMAND_LONG |
                                         |    v                  | SET_POSITION_|
 HTTP :8000  /api/health, /api/telemetry |  api.py (FastAPI) ----+  TARGET_...  |
             /api/command  ------------->|    |                  |              |
             /api/tracking/* ----------->|  tracking.py --> follow.py (10 Hz)   |
             /api/wifi ----------------->|  wifi.py (nmcli)   ^ detections      |
                                         |                    |                 |
 HTTP :8080  /stream.mjpeg  <------------|  stream.py <-- camera.py FrameHub ---+--- Pi camera / USB cam
             /snapshot.jpg               |               (picamera2|OpenCV|test)|
                                         |                                      |
 BLE GATT  SSID/PASSWORD/COMMAND ------->|  ble.py (bless) --> wifi / tracking  |
                                         +--------------------------------------+
```

* **Router.** Bytes from the FC are split into whole MAVLink v1/v2 frames (header length only, no
  CRC check) and sent to every GCS endpoint and to the companion's own parser. Traffic from each GCS
  client is re-framed separately, so a frame from one client is never interleaved with another
  client's or the companion's. GCS traffic goes only to the FC (not to other GCS clients).
  * UDP server `:14550`: any phone that **sends** to the Pi gets the stream back at its address.
    It's dropped after 15 s of silence. QGC and most apps send a heartbeat every second.
  * `mavlink.udp_outputs`: fixed destinations for apps that only listen, e.g. `192.168.4.255:14550`.
  * TCP server `:5760`: multiple clients. A slow client loses frames; it never stalls the router.
  * If the serial port disappears (USB unplugged, FC rebooting) the router reopens it every 2 s.
* **Vehicle.** It parses HEARTBEAT, GLOBAL_POSITION_INT, GPS_RAW_INT, VFR_HUD, SYS_STATUS, STATUSTEXT
  and COMMAND_ACK, but only from the autopilot (sysid 1, compid 1). It ignores GCS heartbeats that
  ArduPilot forwards between its ports, and COMMAND_ACKs addressed to a different GCS. If the FC
  streams no position, it sends `REQUEST_DATA_STREAM` itself (`request_streams`).
* **Safety.** The companion never arms or takes off on its own. Only explicit `/api/command` calls
  do that.

### Drop-in alternative: mavlink-router

You can use [mavlink-router](https://github.com/mavlink-router/mavlink-router) (C++) as the router
instead. Point the companion at it and turn off the built-in endpoints:

```ini
# /etc/mavlink-router/main.conf
[General]
TcpServerPort = 5760

[UartEndpoint pixhawk]
Device = /dev/serial0
Baud = 921600

[UdpEndpoint phones]
Mode = Server
Address = 0.0.0.0
Port = 14550

[UdpEndpoint companion]
Mode = Normal
Address = 127.0.0.1
Port = 14551
```

```yaml
# /etc/pixhawk-companion/config.yaml
mavlink:
  device: udpin:127.0.0.1:14551   # receive from mavlink-router, reply to it
  udp_server_port: 0
  tcp_server_port: 0
```

---

## 2. Files

```
companion/
  companion/              Python package (python -m companion)
    main.py               entry point, wiring, CLI (--config, --sim, ...)
    config.py             typed config dataclasses + YAML loader (unknown keys rejected)
    mavlink_router.py     serial/UDP/TCP links, framer, router
    vehicle.py            VehicleState, COMMAND_LONG/ACK, velocity targets, companion heartbeat
    api.py                HTTP API on :8000
    camera.py             picamera2 / OpenCV / test-pattern sources, FrameHub, overlay
    stream.py             MJPEG server on :8080
    detector.py           MobileNet-SSD, HOG, synthetic detectors
    follow.py             follow-controller math + safety state machine
    tracking.py           detection + 10 Hz control threads
    wifi.py               nmcli provisioning (dry-run off-Pi)
    ble.py                BLE GATT provisioning (bless, optional)
  tests/                  pytest suite (runs on Windows, no hardware)
  scripts/download_models.sh  fetch MobileNet-SSD (binaries are not committed)
  scripts/softap_mode.sh      hotspot 192.168.4.1 for provisioning
  scripts/client_mode.sh      back to a saved WiFi network
  systemd/pixhawk-companion.service
  config.example.yaml     every option, with defaults
  install.sh              Raspberry Pi OS Bookworm installer
  requirements.txt        Pi runtime deps (numpy/OpenCV/picamera2 come from apt)
  requirements-dev.txt    dev/test deps
```

---

## 3. Wiring: Pixhawk 2.4.8 TELEM2 to the Pi UART

Pixhawk 2.4.8 TELEM2 is a 6-pin DF13 connector. Pin 1 is the red wire.

| TELEM2 pin | Signal | Connect to Raspberry Pi |
|---|---|---|
| 1 | +5 V | **Do NOT connect** |
| 2 | TX (out) | **GPIO15 / RXD**, header pin 10 |
| 3 | RX (in) | **GPIO14 / TXD**, header pin 8 |
| 4 | CTS | not connected |
| 5 | RTS | not connected |
| 6 | GND | **GND**, header pin 6 (or any GND) |

* Cross TX and RX: Pixhawk TX goes to Pi RX, and Pixhawk RX goes to Pi TX. Both sides use 3.3 V TTL,
  so you don't need a level shifter.
* **Never connect the Pixhawk's +5 V to the Pi's 3.3 V pins** (or to the GPIO header at all).
* Power the Pi from **its own 5 V BEC** (at least 3 A for a Pi 4/5) into the 5 V pins (2/4) or USB-C.
  Don't power it from the Pixhawk servo rail or TELEM port. The TELEM2 GND wire gives the common
  ground.
* USB alternative: the Pixhawk micro-USB port to a Pi USB port appears as `/dev/ttyACM0`
  (`--device /dev/ttyACM0`). This is fine on the bench. In flight, use TELEM2, because USB
  connection can change the FC's power and arming behaviour.

---

## 4. Raspberry Pi OS (Bookworm) setup

1. `sudo raspi-config` → *Interface Options* → *Serial Port*:
   **login shell over serial: No**, **serial port hardware: Yes**. Then reboot.
2. Give the Pixhawk the full PL011 UART. On Pi 3/4/Zero 2 W, `/dev/serial0` is otherwise the
   *mini UART*, whose baud rate follows the GPU clock, so it's unreliable at 921600. Add one of these
   to `/boot/firmware/config.txt`:
   * `dtoverlay=miniuart-bt`: moves Bluetooth to the mini UART, so **BLE provisioning keeps working**.
     You also need a fixed core clock: `core_freq=250` on Pi 3/Zero 2 W, or `core_freq=500` plus
     `core_freq_min=500` on Pi 4.
   * `dtoverlay=disable-bt` (plus `sudo systemctl disable hciuart`): simplest and most robust, but it
     turns Bluetooth off. Use SoftAP provisioning instead and set `ble.enabled: false`.
   * Pi 5: GPIO14/15 is a dedicated UART and Bluetooth doesn't share it, so no overlay is needed.
     Enable it with raspi-config.

   `sudo ./install.sh --uart miniuart-bt` (or `--uart disable-bt`) does steps 1 and 2 for you.
   With `miniuart-bt` you still need to add the `core_freq` lines yourself.
3. Check it: `ls -l /dev/serial0` should point to `ttyAMA0`. Your user must be in `dialout`
   (install.sh adds it).
4. Camera: Pi cameras work through libcamera/picamera2 (`sudo apt install python3-picamera2`, which
   is preinstalled on desktop images). Test it with `rpicam-hello` (`libcamera-hello` on older images).

### Install

```bash
git clone <this repo> && cd Pixhawk_GCS/companion
sudo ./install.sh                   # apt deps, venv, model download, config, polkit rule, systemd
sudo nano /etc/pixhawk-companion/config.yaml
sudo systemctl restart pixhawk-companion
journalctl -u pixhawk-companion -f
curl http://localhost:8000/api/health
```

install.sh does the following:

* installs apt packages (`python3-opencv`, `python3-picamera2`, `python3-numpy`, NetworkManager, `iw`,
  bluez)
* copies the code to `/opt/pixhawk-companion` and creates a venv with `--system-site-packages`, so
  picamera2 and OpenCV from apt are visible
* runs `pip install -r requirements.txt` and `scripts/download_models.sh`
* creates `/etc/pixhawk-companion/config.yaml`
* adds the user to `dialout,video,netdev,bluetooth`
* installs a polkit rule so the service user may drive NetworkManager
* installs and enables the systemd unit. The unit runs as that user with `CAP_NET_BIND_SERVICE`
  (needed for port 80) and `CAP_NET_ADMIN` (needed for `iw reg set`).

Manual run (development on the Pi):

```bash
cd /opt/pixhawk-companion && venv/bin/python -m companion --config /etc/pixhawk-companion/config.yaml
venv/bin/python -m companion --device /dev/ttyACM0 --baud 115200 --no-ble   # USB, quick bench test
```

---

## 5. ArduPilot parameters (Mission Planner / QGC)

| Parameter | Value | Why |
|---|---|---|
| `SERIAL2_PROTOCOL` | `2` | MAVLink 2 on TELEM2 |
| `SERIAL2_BAUD` | `921` | 921600 baud (must match `mavlink.baud`) |
| `BRD_SER2_RTSCTS` | `0` | no flow-control wires connected |
| `SR2_EXT_STAT` | `2` | SYS_STATUS (battery, sensor health), GPS_RAW_INT (fix, sats, eph→hdop) |
| `SR2_POSITION` | `4` | GLOBAL_POSITION_INT (lat/lon/alt, relative alt) |
| `SR2_EXTRA1` | `4` | ATTITUDE (for GCS apps) |
| `SR2_EXTRA2` | `4` | VFR_HUD (speed, heading) |
| `SR2_EXTRA3` | `2` | BATTERY_STATUS, EKF, vibration (GCS apps) |
| `SR2_RAW_SENS` | `1` | optional |

Notes:

* Rates are per serial port. A GCS that requests streams through the Pi (QGC does this on connect)
  overrides the `SR2_*` rates for **all** clients sharing the link. If `SR2_*` are 0 and no GCS asks,
  the companion requests 4 Hz itself.
* `GUID_TIMEOUT` (default 3 s): ArduCopter stops after this long without a new velocity target. That
  is a second safety net if the companion dies.
* The companion's HEARTBEAT is `MAV_TYPE_ONBOARD_CONTROLLER` from component 191. It doesn't count as
  a GCS heartbeat for `FS_GCS_ENABLE`. Your phone/GCS (normally sysid 255, see `SYSID_MYGCS`) still
  needs to send heartbeats if GCS failsafe is enabled.
* If 921600 is unreliable (clone boards, long wires), use `SERIAL2_BAUD=115` and `mavlink.baud: 115200`.

---

## 6. HTTP API (port 8000)

Implements [PI_API_SPEC.md](../PI_API_SPEC.md). Every response has `success` and `timestamp`
(`2024-01-15T10:30:00Z`). Errors look like this:

```json
{"success": false, "error": "invalid_request", "message": "Missing required parameter: ssid", "code": 400, "timestamp": "..."}
```

| Endpoint | Description |
|---|---|
| `GET /api/health` | `status: "running"`, `version`, plus `mavlink.connected`, router/camera/system stats (CPU temp, load, memory) |
| `GET /api/telemetry` | `data.lat/lon/alt/fix/sats/hdop/speed/heading/timestamp`, plus extras: `relative_alt, armed, mode, battery_voltage, battery_remaining, connected, heartbeat_age ...` |
| `POST /api/tracking/start` | body (optional) `{"mode":"follow","distance":5.0,"height":3.0}`; `mode` is `follow` or `track` → `status:"tracking_started"` |
| `POST /api/tracking/stop` | → `status:"tracking_stopped", reason:"user_requested"` |
| `GET /api/tracking/status` | `status` (`idle`/`tracking_active`/`target_lost`/`error`), `target_detected, target_distance, confidence, tracking_duration`, plus `control_state, standby_reason, reason, bbox, command` |
| `POST /api/wifi` | `{"ssid":"...","password":"...","security":"WPA2","country":"US","hidden":false}`; `security` is `WPA2`, `WPA`, `WPA3` or `OPEN` → `estimated_restart_time: 30`, applied 2 s later |
| `GET /api/wifi` | current mode (`hotspot`/`client`), dry-run flag, last result |
| `POST /api/command` | `{"command": ..., "params": {...}}`, see below |

Field conventions:

* `alt` is AMSL (`GLOBAL_POSITION_INT.alt`); `relative_alt` is above home.
* `fix` is `"No Fix"`, `"2D"` or `"3D"` (RTK and DGPS report `"3D"`; the raw value is in `gps_fix_type`).
* Before any GPS data arrives, `lat/lon/alt` are `0.0`, `sats` is `0` and `hdop` is `99.99` ("unknown").
  The spec fields are always numbers, never `null`, so strict Kotlin parsers don't break.

`/api/command` commands. Each one waits for COMMAND_ACK, `mavlink.command_timeout` = 3 s:

| command | params | behaviour |
|---|---|---|
| `arm_motors` | `force` (bool), `checks` ⊆ `["battery","gps","compass"]` | the companion checks the listed items first (skipped with `force`); `force` sends magic 21196 |
| `disarm` | `force` (bool) | `force` = emergency disarm, even in flight |
| `set_mode` | `mode` (ArduCopter name, case-insensitive: `GUIDED`, `LOITER`, `ALT_HOLD`, `RTL`, `LAND`, `POSHOLD`, `SMART_RTL`, ...) | `MAV_CMD_DO_SET_MODE` |
| `takeoff` | `alt` (1–50 m) | refused (409) unless armed **and** GUIDED |
| `land` / `rtl` | – | mode LAND / RTL |
| `reboot_fc` | – | refused while armed |

HTTP status codes:

* 400 `invalid_request` / `unknown_command`
* 409 `command_rejected` (FC said no; the FC's STATUSTEXT, e.g. `PreArm: GPS not healthy`, is
  included), `precondition_failed`, `precheck_failed`
* 503 `vehicle_not_connected`
* 504 `command_timeout`
* 429 when the rate limit is exceeded
* 401 when `api.api_key` is set and missing (`/api/health` stays open)

```bash
PI=192.168.4.1
curl http://$PI:8000/api/telemetry
curl -X POST http://$PI:8000/api/command -H 'Content-Type: application/json' \
     -d '{"command":"set_mode","params":{"mode":"GUIDED"}}'
curl -X POST http://$PI:8000/api/command -d '{"command":"arm_motors","params":{"checks":["gps","battery"]}}'
curl -X POST http://$PI:8000/api/command -d '{"command":"takeoff","params":{"alt":5}}'
curl -X POST http://$PI:8000/api/tracking/start -d '{"mode":"follow","distance":6}'
curl http://$PI:8000/api/tracking/status
```

The API is also served on `api.extra_ports` (`[80]` in the example config), so the app's SoftAP
wizard can `POST http://192.168.4.1/api/wifi` without a port.

## 7. Camera stream (port 8080)

* `GET /stream.mjpeg`: `multipart/x-mixed-replace; boundary=frame`. Each part has
  `Content-Type: image/jpeg` and `Content-Length`. No-cache headers are set, and extra query
  parameters (cache busters) are ignored. `?overlay=false` turns off the tracking box.
* `GET /snapshot.jpg`, `GET /` (viewer page), `GET /health`.
* Backends (`camera.backend`): `auto` tries picamera2, then OpenCV `VideoCapture(device_index)`, then
  a generated **test pattern**, so the stream works without a camera. Set `width/height/fps/
  jpeg_quality/rotate_180`.
* Frames are encoded only when someone is watching, and one encode is shared by all viewers.

---

## 8. Person tracking and the follow controller

**Detection.** `tracking.detector: auto` uses OpenCV DNN **MobileNet-SSD** (Caffe, VOC class 15
"person", about 5–10 FPS at 300×300 on a Pi 4) if `models/` contains the files from
`scripts/download_models.sh`. Otherwise it uses OpenCV's **HOG** people detector, which is slower and
less robust. OpenCV 5 dropped the Caffe importer, so use the Pi's OpenCV 4.x. When several people are
visible, the controller keeps the box that overlaps the previous target, or else the most confident
one.

**Control law.** This is proportional control, run at `control_hz` = 10 Hz. Detection runs on its
own thread.

```
offset   = (bbox_center_x - 0.5) * 2                  # -1 (left edge) .. +1 (right edge)
yaw_rate = clamp(60 deg/s * deadband(offset, 0.05), +-30 deg/s)        # right -> clockwise

target_h = person_height / (2 * distance * tan(vfov/2))   # desired bbox height for `distance`
err      = (target_h - bbox_h) / target_h             # >0: person too small = too far
vx       = clamp(2.0 * deadband(err, 0.10), -1.0 .. +2.0 m/s)          # forward / backward

vz       = 0, or with "height": -clamp(0.5 * deadband(height - rel_alt, 0.3 m), +-0.5 m/s)
```

The controller sends `SET_POSITION_TARGET_LOCAL_NED` with `MAV_FRAME_BODY_OFFSET_NED` and
`type_mask = 1479` (velocity and yaw rate only). Distance estimates use the same pinhole model with
`person_height_m` (1.7 m) and `camera.vfov_deg`. Mode `track` only yaws (vx = 0).

**Safety rules** (enforced in `follow.py`, unit-tested in `tests/test_follow.py`):

1. Commands are sent **only** while the FC is connected, **armed**, in **GUIDED** and at least
   `min_engage_altitude_m` (1.5 m) above home. Until then the tracker is in `standby` (detection runs
   and the box is drawn, but nothing is sent).
2. It **never arms, takes off or switches into GUIDED itself.** You arm, switch to GUIDED and take off
   (e.g. `/api/command`), then start tracking. You can also start tracking first; it engages once
   airborne in GUIDED.
3. If the pilot switches mode away from GUIDED (RC switch or GCS), tracking **stops immediately**
   (`reason: "mode_changed"`) and no further commands are sent. It also stops on disarm or when the
   heartbeat is lost (`link_lost`).
4. If the target is lost, or its detection is older than 0.5 s, the controller sends **zero velocity**
   (hover). Status is `target_lost`.
5. If the target stays lost for `lost_timeout_s` (5 s), the controller switches to **LOITER**
   (`lost_mode`) and stops (`reason: "target_lost_timeout"`).
6. All outputs are clamped. `POST /api/tracking/stop` sends one zero-velocity command, so the
   vehicle holds position in GUIDED.
7. If the companion crashes, ArduCopter's `GUID_TIMEOUT` stops the vehicle. **Always have an RC
   transmitter** with a LOITER/ALT_HOLD switch to take over.

Tuning lives under `tracking:` in the config. Start conservatively, e.g. `max_forward_speed: 1.0`,
and fly in an open field.

---

## 9. WiFi provisioning

**SoftAP flow.**

1. `sudo scripts/softap_mode.sh [SSID] [PASSWORD]` creates the NetworkManager hotspot
   `pixhawk-hotspot` on 192.168.4.1 with DHCP. It gets autoconnect priority −10, so it acts as the
   boot fallback when no known network is in range.
2. The phone joins it, and the app `POST`s `/api/wifi`.
3. About 2 s later the Pi runs:
   ```
   [iw reg set <country>]
   nmcli connection delete id gcs-<ssid>
   nmcli connection add type wifi ifname wlan0 con-name gcs-<ssid> ssid <ssid> \
         connection.autoconnect yes connection.autoconnect-priority 10 wifi-sec.key-mgmt wpa-psk wifi-sec.psk ****
   nmcli --wait 45 connection up id gcs-<ssid>
   ```
   If joining fails (for example, a wrong password), the hotspot is brought back up so the phone can
   retry.
4. The hotspot goes down, the phone returns to the home network, and finds the Pi at
   `<hostname>.local` (avahi).

* `scripts/client_mode.sh [connection]` switches back from hotspot to a saved network by hand.
* **Dry-run.** On non-Linux hosts, or when `nmcli` is missing (and always with `--sim` unless
  `wifi.dry_run: false`), commands are only logged, with the password masked.
* Passwords are passed to nmcli as arguments, so other local users can briefly see them in `ps`.
  This is acceptable on a single-user Pi.

**BLE GATT** (`ble.enabled`, needs `pip install bless` and BlueZ):

| Characteristic | UUID | Access | Content |
|---|---|---|---|
| service | `0000abcd-0000-1000-8000-00805f9b34fb` | | |
| SSID | `0000abce-…` | read/write | UTF-8 |
| Password | `0000abcf-…` | write only | UTF-8 |
| Command | `0000abd0-…` | read/write/notify | write `TRACK_START`, `TRACK_STOP`, `APPLY_WIFI`; read/notify status (`OK TRACK_START`, `WIFI_APPLYING <ssid>`, `ERR ...`) |

Writing the SSID and password applies them after 2 s. `APPLY_WIFI` applies immediately. Credentials
are applied once either way, through the same nmcli code as `/api/wifi`. For an open network, write
the SSID, then `APPLY_WIFI`. If bless or the adapter is unavailable, BLE is disabled with a log line
and everything else keeps running.

---

## 10. Testing

### Unit and integration tests (any OS, no hardware)

```bash
cd companion
python -m pip install -r requirements-dev.txt
python -m pytest
```

The tests cover:

* the API, using FastAPI TestClient against a fake ArduCopter that speaks real MAVLink and answers
  COMMAND_LONG with COMMAND_ACK
* follow-controller math and gating: deadbands, clamps, lost target → hover → LOITER, GUIDED-only,
  pilot override
* router byte forwarding over real local UDP and TCP sockets
* MAVLink parsing and encoding (frame 9, type_mask 1479, compid 191)
* MJPEG format
* nmcli command construction and fallback
* BLE logic
* config validation

### Against SITL or a simulator: `--sim`

```bash
# ArduPilot SITL (on a Linux PC/WSL): send a MAVLink output to the companion
sim_vehicle.py -v ArduCopter --out=udp:127.0.0.1:14551
python -m companion --config dev.yaml --sim                       # = udpin:0.0.0.0:14551
python -m companion --config dev.yaml --sim tcp:127.0.0.1:5760    # or connect to SITL's TCP port
python -m companion --config dev.yaml --sim udpin:0.0.0.0:14560   # e.g. the tools/ fake vehicle
```

`--sim` uses the given mavutil-style connection (`udpin:`, `udp:`, `udpout:`, `tcp:`, or a serial
device) instead of `mavlink.device`, and forces WiFi dry-run. If our TCP server's port would clash with
SITL's own 5760, it is skipped. Suggested `dev.yaml` for a PC (no camera, no BLE, and the follow loop
exercised by a synthetic moving "person"):

```yaml
camera: {backend: test}
tracking: {detector: synthetic}
ble: {enabled: false}
```

Then:

1. `set_mode GUIDED`
2. `arm_motors`
3. `takeoff {alt: 10}`
4. `POST /api/tracking/start`

The SITL copter yaws and moves after the synthetic target, which disappears for 3 s every 40 s
(watch it hover). Switch SITL to LOITER and tracking stops. Open `http://localhost:8080/` to see the
overlay.

---

## 11. Troubleshooting

| Symptom | Check |
|---|---|
| `/api/health` shows `mavlink.connected: false` | Wiring (TX↔RX crossed? GND?), `SERIAL2_PROTOCOL=2`, baud matches, serial console disabled, `ls -l /dev/serial0`, user in `dialout`. Check `master_receiving` / `master_error` in `/api/health` under `mavlink.router` and look at `journalctl -u pixhawk-companion`. |
| Garbage / intermittent link at 921600 | Mini UART in use: apply `miniuart-bt`/`disable-bt` (section 4) or drop to 115200. |
| Telemetry all zeros but connected | FC not streaming: set `SR2_*` or leave `request_streams: true`. Indoors there may be no GPS fix (`fix: "No Fix"`, `hdop: 99.99`). |
| Phone gets no MAVLink over UDP | The app must send to `<pi>:14550` first, or add its IP/broadcast to `mavlink.udp_outputs`. |
| `/api/command` returns 409 `command_rejected` | Read the message: it carries the FC's STATUSTEXT (PreArm failures, etc.). |
| `/api/command` returns 504 | FC not answering: link quality, wrong `target_system` (use `0` to auto-detect). |
| Tracking stays `standby` | `standby_reason` in `/api/tracking/status`: must be armed, GUIDED and above 1.5 m. |
| Tracking `error` / detector `hog` | Model missing (`scripts/download_models.sh`) or OpenCV 5 (no Caffe); see the log. |
| Stream shows a test pattern | No camera found: `rpicam-hello`, ribbon cable, `camera.backend`, user in `video` group. |
| `POST /api/wifi` does nothing | Dry-run (see `GET /api/wifi` → `dry_run_reason`), polkit rule missing, or check the log for nmcli output. |
| BLE not advertising | `pip show bless`, `systemctl status bluetooth`, Bluetooth not disabled by `disable-bt`, user in `bluetooth` group. |
| Port 80 / 8000 error at start | Port already in use or missing `CAP_NET_BIND_SERVICE`. Other servers keep running; see the log. |

---

## 12. Known limitations

* Verified on Windows only (Python 3.12, using the test suite and a `--sim` smoke run with a fake FC
  over UDP). The following are implemented to their documented APIs but **not exercised on real
  hardware here**:
  * picamera2 capture
  * BLE (bless/BlueZ)
  * nmcli and iw execution
  * the systemd unit and install.sh
  * the 921600 UART link
* The router does not do mavlink-router's per-system routing table. GCS→GCS forwarding is off, and
  everything from the FC goes to every client.
* Distance estimates assume an upright, fully visible 1.7 m person. Partial views produce wrong
  ranges, and therefore wrong forward speed. Keep speed limits conservative.
* The Qt doc's optional "UDP JSON telemetry on port 14555" mode is not implemented. The app's HTTP
  polling mode (`/api/telemetry`) is.
