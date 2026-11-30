"""Vehicle state tracking and MAVLink command helpers.

The :class:`Vehicle` parses the FC byte stream (fed by the router) into a thread-safe
:class:`VehicleState`, and sends its own messages as ``source_system``/``source_component``
(default 1/191 = MAV_COMP_ID_ONBOARD_COMPUTER), including a 1 Hz companion HEARTBEAT.
"""

from __future__ import annotations

import logging
import math
import threading
import time
from collections import deque
from dataclasses import dataclass, field, replace
from typing import Callable, Optional, Protocol, Sequence

from pymavlink.dialects.v20 import ardupilotmega as mavlink

from .config import MavlinkConfig

log = logging.getLogger(__name__)

#: ArduCopter custom_mode numbers (ArduCopter/mode.h).
COPTER_MODES: dict[str, int] = {
    "STABILIZE": 0,
    "ACRO": 1,
    "ALT_HOLD": 2,
    "AUTO": 3,
    "GUIDED": 4,
    "LOITER": 5,
    "RTL": 6,
    "CIRCLE": 7,
    "LAND": 9,
    "DRIFT": 11,
    "SPORT": 13,
    "FLIP": 14,
    "AUTOTUNE": 15,
    "POSHOLD": 16,
    "BRAKE": 17,
    "THROW": 18,
    "AVOID_ADSB": 19,
    "GUIDED_NOGPS": 20,
    "SMART_RTL": 21,
    "FLOWHOLD": 22,
    "FOLLOW": 23,
    "ZIGZAG": 24,
    "SYSTEMID": 25,
    "AUTOROTATE": 26,
    "AUTO_RTL": 27,
    "TURTLE": 28,
}
COPTER_MODE_NAMES: dict[int, str] = {v: k for k, v in COPTER_MODES.items()}
_MODE_ALIASES = {
    "ALTHOLD": "ALT_HOLD",
    "POS_HOLD": "POSHOLD",
    "SMARTRTL": "SMART_RTL",
    "GUIDED_NO_GPS": "GUIDED_NOGPS",
    "AUTORTL": "AUTO_RTL",
}

MAV_RESULT_NAMES: dict[int, str] = {
    0: "ACCEPTED",
    1: "TEMPORARILY_REJECTED",
    2: "DENIED",
    3: "UNSUPPORTED",
    4: "FAILED",
    5: "IN_PROGRESS",
    6: "CANCELLED",
}
GPS_FIX_NAMES: dict[int, str] = {
    0: "NO_GPS",
    1: "NO_FIX",
    2: "2D_FIX",
    3: "3D_FIX",
    4: "DGPS",
    5: "RTK_FLOAT",
    6: "RTK_FIXED",
    7: "STATIC",
    8: "PPP",
}

FORCE_ARM_MAGIC = 21196  # param2 for MAV_CMD_COMPONENT_ARM_DISARM to bypass checks
UINT16_MAX = 65535

#: SET_POSITION_TARGET_LOCAL_NED type_mask: use vx/vy/vz + yaw_rate, ignore position, accel and yaw.
VELOCITY_YAWRATE_TYPE_MASK = (
    mavlink.POSITION_TARGET_TYPEMASK_X_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_Y_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_Z_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_AX_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_AY_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_AZ_IGNORE
    | mavlink.POSITION_TARGET_TYPEMASK_YAW_IGNORE
)  # == 1479


def normalize_mode_name(name: str) -> Optional[str]:
    """Return the canonical ArduCopter mode name, or None if unknown."""
    key = name.strip().upper().replace("-", "_").replace(" ", "_")
    key = _MODE_ALIASES.get(key, key)
    return key if key in COPTER_MODES else None


def fix_label(fix_type: int) -> str:
    """Map GPS_RAW_INT.fix_type to the API's ``"No Fix" | "2D" | "3D"``."""
    if fix_type >= 3:
        return "3D"
    if fix_type == 2:
        return "2D"
    return "No Fix"


@dataclass
class VehicleState:
    """Snapshot of the flight controller state (copy returned by :meth:`Vehicle.snapshot`)."""

    connected: bool = False
    heartbeat_age: Optional[float] = None
    sysid: Optional[int] = None
    vehicle_type: int = 0
    armed: bool = False
    mode: str = "UNKNOWN"
    custom_mode: int = -1
    base_mode: int = 0
    system_status: int = 0
    lat: float = 0.0
    lon: float = 0.0
    alt: float = 0.0  # AMSL metres (GLOBAL_POSITION_INT.alt)
    relative_alt: Optional[float] = None  # metres above home
    position_age: Optional[float] = None
    vx: float = 0.0  # NED m/s
    vy: float = 0.0
    vz: float = 0.0
    heading: float = 0.0  # degrees 0..360
    groundspeed: float = 0.0  # m/s
    airspeed: float = 0.0
    climb: float = 0.0
    throttle: int = 0
    gps_fix_type: int = 0
    satellites: int = 0
    hdop: Optional[float] = None
    battery_voltage: Optional[float] = None
    battery_current: Optional[float] = None
    battery_remaining: Optional[int] = None
    have_sys_status: bool = False
    sensors_present: int = 0
    sensors_enabled: int = 0
    sensors_health: int = 0

    @property
    def fix(self) -> str:
        return fix_label(self.gps_fix_type)

    @property
    def compass_healthy(self) -> Optional[bool]:
        bit = mavlink.MAV_SYS_STATUS_SENSOR_3D_MAG
        if not self.have_sys_status or not self.sensors_present & bit:
            return None
        return bool(self.sensors_health & bit)


@dataclass
class CommandResult:
    command: int
    name: str
    result: Optional[int]  # MAV_RESULT, or None on timeout
    elapsed: float
    statustexts: list[str] = field(default_factory=list)

    @property
    def accepted(self) -> bool:
        return self.result == mavlink.MAV_RESULT_ACCEPTED

    @property
    def timed_out(self) -> bool:
        return self.result is None

    @property
    def result_name(self) -> str:
        if self.result is None:
            return "TIMEOUT"
        return MAV_RESULT_NAMES.get(self.result, str(self.result))


class VehicleLike(Protocol):
    """What the follow controller needs from a vehicle (real or fake)."""

    def snapshot(self) -> VehicleState: ...

    def send_velocity_body(self, vx: float, vy: float, vz: float, yaw_rate: float) -> None: ...

    def set_mode(self, mode: str, timeout: Optional[float] = None) -> CommandResult: ...


@dataclass
class _AckWaiter:
    command: int
    event: threading.Event = field(default_factory=threading.Event)
    result: Optional[int] = None
    in_progress: bool = False


class Vehicle:
    """Live vehicle state + command sender. Thread-safe."""

    def __init__(
        self,
        cfg: MavlinkConfig,
        to_fc: Callable[[bytes], object],
        to_gcs: Optional[Callable[[bytes], object]] = None,
    ) -> None:
        self.cfg = cfg
        self._to_fc = to_fc
        self._to_gcs = to_gcs
        self._target_system = cfg.target_system
        self._target_component = cfg.target_component
        self._rx = mavlink.MAVLink(None)
        self._rx.robust_parsing = True
        self._rx_lock = threading.Lock()
        self._tx = mavlink.MAVLink(None, srcSystem=cfg.source_system, srcComponent=cfg.source_component)
        self._tx_lock = threading.Lock()
        self._state = VehicleState()
        self._state_lock = threading.Lock()
        self._last_heartbeat: Optional[float] = None
        self._last_position: Optional[float] = None
        self._have_vfr_hud = False
        self._statustexts: deque[tuple[float, int, str]] = deque(maxlen=50)
        self._ack_waiters: dict[int, list[_AckWaiter]] = {}
        self._ack_lock = threading.Lock()
        self._boot = time.monotonic()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._last_stream_request = 0.0
        self.messages_received = 0

    # ------------------------------------------------------------------ lifecycle
    def start(self) -> None:
        """Start the companion heartbeat / stream-request thread."""
        self._stop.clear()
        self._thread = threading.Thread(target=self._heartbeat_loop, name="companion-heartbeat", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)

    def _heartbeat_loop(self) -> None:
        period = 1.0 / max(self.cfg.heartbeat_hz, 0.1)
        while not self._stop.is_set():
            try:
                self.send_heartbeat()
                self._maybe_request_streams()
            except Exception:  # noqa: BLE001
                log.exception("heartbeat loop error")
            self._stop.wait(period)

    def _maybe_request_streams(self) -> None:
        if not self.cfg.request_streams or not self.is_connected():
            return
        now = time.monotonic()
        position_stale = self._last_position is None or now - self._last_position > 5.0
        if position_stale and now - self._last_stream_request > 10.0:
            self._last_stream_request = now
            log.info("no position telemetry from FC; requesting data streams at %d Hz", self.cfg.stream_rate_hz)
            self.request_data_streams(self.cfg.stream_rate_hz)

    # ------------------------------------------------------------------ receive path
    def handle_bytes(self, data: bytes) -> None:
        """Feed raw bytes from the FC link (called by the router for every frame)."""
        with self._rx_lock:
            try:
                msgs = self._rx.parse_buffer(data) or []
            except Exception as exc:  # noqa: BLE001 - malformed input must never kill the router
                log.debug("MAVLink parse error: %s", exc)
                return
        for msg in msgs:
            if msg.get_type() != "BAD_DATA":
                self.handle_message(msg)

    def handle_message(self, msg: mavlink.MAVLink_message) -> None:
        mtype = msg.get_type()
        src_sys, src_comp = msg.get_srcSystem(), msg.get_srcComponent()
        now = time.monotonic()

        if mtype == "HEARTBEAT":
            if msg.autopilot == mavlink.MAV_AUTOPILOT_INVALID or msg.type == mavlink.MAV_TYPE_GCS:
                return  # GCS / companion / gimbal heartbeats forwarded by the FC
            if self._target_system == 0:
                self._target_system = src_sys
                log.info("adopted autopilot sysid %d", src_sys)
            if src_sys != self._target_system or src_comp != self._target_component:
                return
            self._handle_heartbeat(msg, now)
            return

        if src_sys != self._target_system or src_comp != self._target_component:
            return
        self.messages_received += 1

        with self._state_lock:
            s = self._state
            if mtype == "GLOBAL_POSITION_INT":
                s.lat = msg.lat / 1e7
                s.lon = msg.lon / 1e7
                s.alt = msg.alt / 1000.0
                s.relative_alt = msg.relative_alt / 1000.0
                s.vx, s.vy, s.vz = msg.vx / 100.0, msg.vy / 100.0, msg.vz / 100.0
                if not self._have_vfr_hud:
                    s.groundspeed = math.hypot(s.vx, s.vy)
                    if msg.hdg != UINT16_MAX:
                        s.heading = msg.hdg / 100.0
                self._last_position = now
            elif mtype == "GPS_RAW_INT":
                s.gps_fix_type = msg.fix_type
                s.satellites = 0 if msg.satellites_visible == 255 else msg.satellites_visible
                s.hdop = None if msg.eph == UINT16_MAX else msg.eph / 100.0
            elif mtype == "VFR_HUD":
                self._have_vfr_hud = True
                s.groundspeed = float(msg.groundspeed)
                s.airspeed = float(msg.airspeed)
                s.heading = float(msg.heading)
                s.climb = float(msg.climb)
                s.throttle = int(msg.throttle)
            elif mtype == "SYS_STATUS":
                s.have_sys_status = True
                s.battery_voltage = None if msg.voltage_battery == UINT16_MAX else msg.voltage_battery / 1000.0
                s.battery_current = None if msg.current_battery == -1 else msg.current_battery / 100.0
                s.battery_remaining = None if msg.battery_remaining == -1 else int(msg.battery_remaining)
                s.sensors_present = msg.onboard_control_sensors_present
                s.sensors_enabled = msg.onboard_control_sensors_enabled
                s.sensors_health = msg.onboard_control_sensors_health

        if mtype == "STATUSTEXT":
            text = msg.text if isinstance(msg.text, str) else bytes(msg.text).decode("utf-8", "replace")
            text = text.rstrip("\x00").strip()
            self._statustexts.append((now, int(msg.severity), text))
            if msg.severity <= mavlink.MAV_SEVERITY_WARNING:
                log.warning("FC: %s", text)
            else:
                log.info("FC: %s", text)
        elif mtype == "COMMAND_ACK":
            self._handle_ack(msg)

    def _handle_heartbeat(self, msg: mavlink.MAVLink_message, now: float) -> None:
        armed = bool(msg.base_mode & mavlink.MAV_MODE_FLAG_SAFETY_ARMED)
        if msg.base_mode & mavlink.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED:
            mode = COPTER_MODE_NAMES.get(msg.custom_mode, f"MODE_{msg.custom_mode}")
        else:
            mode = "UNKNOWN"
        with self._state_lock:
            s = self._state
            first = self._last_heartbeat is None or now - self._last_heartbeat > self.cfg.heartbeat_timeout
            changed = (s.mode, s.armed) != (mode, armed)
            s.sysid = msg.get_srcSystem()
            s.vehicle_type = msg.type
            s.armed = armed
            s.mode = mode
            s.custom_mode = msg.custom_mode
            s.base_mode = msg.base_mode
            s.system_status = msg.system_status
            self._last_heartbeat = now
        if first:
            log.info("flight controller heartbeat: sysid %d, mode %s, %s", s.sysid, mode, "ARMED" if armed else "disarmed")
        elif changed:
            log.info("vehicle now %s, %s", mode, "ARMED" if armed else "disarmed")

    def _handle_ack(self, msg: mavlink.MAVLink_message) -> None:
        # MAVLink2 ACKs carry the original sender; ignore ACKs meant for another GCS on the same link.
        tgt_sys = getattr(msg, "target_system", 0)
        tgt_comp = getattr(msg, "target_component", 0)
        if tgt_sys not in (0, self.cfg.source_system) or tgt_comp not in (0, self.cfg.source_component):
            return
        with self._ack_lock:
            waiters = list(self._ack_waiters.get(msg.command, []))
        for w in waiters:
            if msg.result == mavlink.MAV_RESULT_IN_PROGRESS:
                w.in_progress = True
                continue
            w.result = msg.result
            w.event.set()

    # ------------------------------------------------------------------ state access
    def is_connected(self) -> bool:
        hb = self._last_heartbeat
        return hb is not None and time.monotonic() - hb < self.cfg.heartbeat_timeout

    def snapshot(self) -> VehicleState:
        now = time.monotonic()
        with self._state_lock:
            snap = replace(self._state)
            hb, pos = self._last_heartbeat, self._last_position
        snap.heartbeat_age = None if hb is None else round(now - hb, 3)
        snap.position_age = None if pos is None else round(now - pos, 3)
        snap.connected = hb is not None and now - hb < self.cfg.heartbeat_timeout
        return snap

    def statustexts(self, since: float = 0.0) -> list[str]:
        return [text for ts, _sev, text in list(self._statustexts) if ts >= since]

    @property
    def target_system(self) -> int:
        return self._target_system

    # ------------------------------------------------------------------ send path
    def _send(self, msg: mavlink.MAVLink_message, to_gcs: bool = False) -> None:
        with self._tx_lock:
            buf = msg.pack(self._tx)
            self._tx.seq = (self._tx.seq + 1) % 256
            self._to_fc(buf)
            if to_gcs and self._to_gcs is not None:
                self._to_gcs(buf)

    def send_heartbeat(self) -> None:
        msg = self._tx.heartbeat_encode(
            mavlink.MAV_TYPE_ONBOARD_CONTROLLER,
            mavlink.MAV_AUTOPILOT_INVALID,
            0,
            0,
            mavlink.MAV_STATE_ACTIVE,
        )
        self._send(msg, to_gcs=self.cfg.companion_heartbeat_to_gcs)

    def request_data_streams(self, rate_hz: int) -> None:
        msg = self._tx.request_data_stream_encode(
            self._target_system or 1, self._target_component, mavlink.MAV_DATA_STREAM_ALL, int(rate_hz), 1
        )
        self._send(msg)

    def send_velocity_body(self, vx: float, vy: float, vz: float, yaw_rate: float) -> None:
        """Body-frame velocity (m/s, z down) + yaw rate (rad/s) via SET_POSITION_TARGET_LOCAL_NED.

        Only has an effect in GUIDED mode; ArduCopter stops after ~3 s without a new target.
        """
        time_boot_ms = int((time.monotonic() - self._boot) * 1000) & 0xFFFFFFFF
        msg = self._tx.set_position_target_local_ned_encode(
            time_boot_ms,
            self._target_system or 1,
            self._target_component,
            mavlink.MAV_FRAME_BODY_OFFSET_NED,
            VELOCITY_YAWRATE_TYPE_MASK,
            0.0, 0.0, 0.0,
            float(vx), float(vy), float(vz),
            0.0, 0.0, 0.0,
            0.0, float(yaw_rate),
        )
        self._send(msg)

    def send_command_long(
        self,
        command: int,
        params: Sequence[float] = (),
        timeout: Optional[float] = None,
        retries: int = 1,
        name: str = "",
    ) -> CommandResult:
        """Send COMMAND_LONG and wait for the matching COMMAND_ACK (retrying with confirmation+1)."""
        p = [float(x) for x in params] + [0.0] * (7 - len(params))
        total = self.cfg.command_timeout if timeout is None else timeout
        attempts = max(1, retries + 1)
        waiter = _AckWaiter(command)
        with self._ack_lock:
            self._ack_waiters.setdefault(command, []).append(waiter)
        t0 = time.monotonic()
        try:
            for confirmation in range(attempts):
                msg = self._tx.command_long_encode(
                    self._target_system or 1, self._target_component, command, confirmation, *p
                )
                self._send(msg)
                last = confirmation == attempts - 1
                deadline = t0 + total if (last or waiter.in_progress) else t0 + total * (confirmation + 1) / attempts
                if waiter.event.wait(max(0.0, deadline - time.monotonic())):
                    break
                if waiter.in_progress:  # FC is working on it; don't resend, just wait out the timeout
                    waiter.event.wait(max(0.0, t0 + total - time.monotonic()))
                    break
        finally:
            with self._ack_lock:
                lst = self._ack_waiters.get(command, [])
                if waiter in lst:
                    lst.remove(waiter)
                if not lst:
                    self._ack_waiters.pop(command, None)
        if waiter.result is not None and waiter.result != mavlink.MAV_RESULT_ACCEPTED:
            time.sleep(0.15)  # PreArm/Arm STATUSTEXTs can trail the ACK slightly
        return CommandResult(
            command=command,
            name=name or str(command),
            result=waiter.result,
            elapsed=round(time.monotonic() - t0, 3),
            statustexts=self.statustexts(since=t0),
        )

    # High-level commands --------------------------------------------------------
    def arm(self, force: bool = False, timeout: Optional[float] = None) -> CommandResult:
        return self.send_command_long(
            mavlink.MAV_CMD_COMPONENT_ARM_DISARM, [1, FORCE_ARM_MAGIC if force else 0], timeout, name="arm"
        )

    def disarm(self, force: bool = False, timeout: Optional[float] = None) -> CommandResult:
        return self.send_command_long(
            mavlink.MAV_CMD_COMPONENT_ARM_DISARM, [0, FORCE_ARM_MAGIC if force else 0], timeout, name="disarm"
        )

    def set_mode(self, mode: str, timeout: Optional[float] = None) -> CommandResult:
        canonical = normalize_mode_name(mode)
        if canonical is None:
            raise ValueError(f"unknown ArduCopter mode: {mode}")
        return self.send_command_long(
            mavlink.MAV_CMD_DO_SET_MODE,
            [mavlink.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, COPTER_MODES[canonical]],
            timeout,
            name=f"set_mode:{canonical}",
        )

    def takeoff(self, alt: float, timeout: Optional[float] = None) -> CommandResult:
        return self.send_command_long(mavlink.MAV_CMD_NAV_TAKEOFF, [0, 0, 0, 0, 0, 0, alt], timeout, name="takeoff")

    def reboot_autopilot(self, timeout: Optional[float] = None) -> CommandResult:
        return self.send_command_long(
            mavlink.MAV_CMD_PREFLIGHT_REBOOT_SHUTDOWN, [1, 0], timeout, retries=0, name="reboot"
        )
