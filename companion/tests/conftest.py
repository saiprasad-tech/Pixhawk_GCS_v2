"""Shared test fixtures: a fake ArduCopter autopilot speaking real MAVLink, fake vehicle, fake clock."""

from __future__ import annotations

from dataclasses import replace
from typing import Optional

import pytest
from pymavlink.dialects.v20 import ardupilotmega as mavlink

from companion.config import MavlinkConfig
from companion.vehicle import COPTER_MODES, CommandResult, Vehicle, VehicleState


class FakeAutopilot:
    """Plays the Pixhawk: emits telemetry as sysid 1 / compid 1 and answers COMMAND_LONG with COMMAND_ACK.

    Use :meth:`to_fc` as the Vehicle's ``to_fc`` sink. ACKs are delivered synchronously.
    """

    def __init__(self) -> None:
        self.mav = mavlink.MAVLink(None, srcSystem=1, srcComponent=1)
        self.parser = mavlink.MAVLink(None)
        self.parser.robust_parsing = True
        self.vehicle: Optional[Vehicle] = None
        self.armed = False
        self.custom_mode = COPTER_MODES["STABILIZE"]
        self.respond = True
        self.ack_results: dict[int, int] = {}  # command id -> MAV_RESULT override
        self.reject_text: Optional[str] = None
        self.received: list[mavlink.MAVLink_message] = []

    # ----- vehicle -> FC -----
    def to_fc(self, data: bytes) -> None:
        for msg in self.parser.parse_buffer(data) or []:
            if msg.get_type() == "BAD_DATA":
                continue
            self.received.append(msg)
            if msg.get_type() == "COMMAND_LONG" and self.respond:
                self._handle_command(msg)

    def _handle_command(self, msg: mavlink.MAVLink_message) -> None:
        result = self.ack_results.get(msg.command, mavlink.MAV_RESULT_ACCEPTED)
        changed = False
        if result == mavlink.MAV_RESULT_ACCEPTED:
            if msg.command == mavlink.MAV_CMD_COMPONENT_ARM_DISARM:
                self.armed = msg.param1 == 1
                changed = True
            elif msg.command == mavlink.MAV_CMD_DO_SET_MODE:
                self.custom_mode = int(msg.param2)
                changed = True
        elif self.reject_text:
            self.feed(self.mav.statustext_encode(mavlink.MAV_SEVERITY_CRITICAL, self.reject_text.encode()))
        self.feed(self.mav.command_ack_encode(msg.command, result, 0, 0, msg.get_srcSystem(), msg.get_srcComponent()))
        if changed:
            self.send_heartbeat()

    # ----- FC -> vehicle -----
    def feed(self, msg: mavlink.MAVLink_message) -> None:
        assert self.vehicle is not None, "attach a vehicle first"
        buf = msg.pack(self.mav)
        self.mav.seq = (self.mav.seq + 1) % 256
        self.vehicle.handle_bytes(buf)

    def send_heartbeat(self) -> None:
        base = mavlink.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED | (mavlink.MAV_MODE_FLAG_SAFETY_ARMED if self.armed else 0)
        state = mavlink.MAV_STATE_ACTIVE if self.armed else mavlink.MAV_STATE_STANDBY
        self.feed(self.mav.heartbeat_encode(
            mavlink.MAV_TYPE_QUADROTOR, mavlink.MAV_AUTOPILOT_ARDUPILOTMEGA, base, self.custom_mode, state
        ))

    def set_state(self, armed: bool, mode: str) -> None:
        self.armed = armed
        self.custom_mode = COPTER_MODES[mode]
        self.send_heartbeat()

    def send_telemetry(
        self,
        lat: float = 37.7749,
        lon: float = -122.4194,
        alt: float = 120.5,
        relative_alt: float = 10.0,
        fix_type: int = 3,
        sats: int = 12,
        eph: int = 120,
        groundspeed: float = 1.5,
        heading: int = 90,
        battery: int = 85,
    ) -> None:
        self.feed(self.mav.global_position_int_encode(
            1000, int(lat * 1e7), int(lon * 1e7), int(alt * 1000), int(relative_alt * 1000), 150, 0, -10, 9000
        ))
        self.feed(self.mav.gps_raw_int_encode(
            1000000, fix_type, int(lat * 1e7), int(lon * 1e7), int(alt * 1000), eph, 65535, 150, 9000, sats
        ))
        self.feed(self.mav.vfr_hud_encode(0.0, groundspeed, heading, 40, alt, 0.1))
        mag = mavlink.MAV_SYS_STATUS_SENSOR_3D_MAG
        self.feed(self.mav.sys_status_encode(mag, mag, mag, 300, 12600, 1550, battery, 0, 0, 0, 0, 0, 0))

    # ----- helpers -----
    def messages(self, mtype: str) -> list[mavlink.MAVLink_message]:
        return [m for m in self.received if m.get_type() == mtype]

    def commands(self, command: int) -> list[mavlink.MAVLink_message]:
        return [m for m in self.messages("COMMAND_LONG") if m.command == command]


class FakeVehicle:
    """Minimal VehicleLike for follow-controller tests."""

    def __init__(self, **state: object) -> None:
        defaults: dict[str, object] = dict(connected=True, armed=True, mode="GUIDED", relative_alt=10.0)
        defaults.update(state)
        self.state = VehicleState(**defaults)  # type: ignore[arg-type]
        self.velocity: list[tuple[float, float, float, float]] = []
        self.modes: list[str] = []
        self.mode_result = mavlink.MAV_RESULT_ACCEPTED

    def snapshot(self) -> VehicleState:
        return replace(self.state)

    def send_velocity_body(self, vx: float, vy: float, vz: float, yaw_rate: float) -> None:
        self.velocity.append((vx, vy, vz, yaw_rate))

    def set_mode(self, mode: str, timeout: Optional[float] = None) -> CommandResult:
        self.modes.append(mode)
        if self.mode_result == mavlink.MAV_RESULT_ACCEPTED:
            self.state.mode = mode
        return CommandResult(mavlink.MAV_CMD_DO_SET_MODE, f"set_mode:{mode}", self.mode_result, 0.0)


class FakeClock:
    def __init__(self, t: float = 1000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t

    def advance(self, dt: float) -> None:
        self.t += dt


@pytest.fixture
def fc_vehicle() -> tuple[Vehicle, FakeAutopilot]:
    """A real Vehicle wired to a FakeAutopilot (short command timeout)."""
    fc = FakeAutopilot()
    cfg = MavlinkConfig(command_timeout=0.4, companion_heartbeat_to_gcs=False)
    vehicle = Vehicle(cfg, to_fc=fc.to_fc)
    fc.vehicle = vehicle
    return vehicle, fc


@pytest.fixture
def clock() -> FakeClock:
    return FakeClock()
