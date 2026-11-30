"""Vehicle: MAVLink parsing into state, COMMAND_ACK handling and message encoding."""

from __future__ import annotations

import math

import pytest
from pymavlink.dialects.v20 import ardupilotmega as mavlink

from companion.config import MavlinkConfig
from companion.vehicle import (
    FORCE_ARM_MAGIC,
    VELOCITY_YAWRATE_TYPE_MASK,
    Vehicle,
    fix_label,
    normalize_mode_name,
)

from .conftest import FakeAutopilot


def test_heartbeat_and_telemetry_parsing(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    assert not vehicle.is_connected()
    fc.set_state(armed=True, mode="GUIDED")
    fc.send_telemetry(lat=12.3456789, lon=-1.25, alt=55.5, relative_alt=7.25, sats=9, eph=95, battery=77)
    s = vehicle.snapshot()
    assert s.connected and s.armed and s.mode == "GUIDED"
    assert s.lat == pytest.approx(12.3456789) and s.lon == pytest.approx(-1.25)
    assert s.alt == pytest.approx(55.5) and s.relative_alt == pytest.approx(7.25)
    assert s.fix == "3D" and s.satellites == 9 and s.hdop == pytest.approx(0.95)
    assert s.groundspeed == pytest.approx(1.5) and s.heading == pytest.approx(90)
    assert s.battery_remaining == 77 and s.battery_voltage == pytest.approx(12.6)
    assert s.compass_healthy is True


def test_unknown_hdop_and_fix_labels(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.send_heartbeat()
    fc.send_telemetry(fix_type=1, eph=65535, sats=255)
    s = vehicle.snapshot()
    assert s.hdop is None and s.satellites == 0 and s.fix == "No Fix"
    assert [fix_label(i) for i in (0, 1, 2, 3, 6)] == ["No Fix", "No Fix", "2D", "3D", "3D"]


def test_ignores_gcs_and_other_component_heartbeats(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, _fc = fc_vehicle
    gcs = mavlink.MAVLink(None, srcSystem=255, srcComponent=190)
    vehicle.handle_bytes(gcs.heartbeat_encode(mavlink.MAV_TYPE_GCS, mavlink.MAV_AUTOPILOT_INVALID, 0, 0, 0).pack(gcs))
    gimbal = mavlink.MAVLink(None, srcSystem=1, srcComponent=154)
    vehicle.handle_bytes(gimbal.heartbeat_encode(mavlink.MAV_TYPE_GIMBAL, mavlink.MAV_AUTOPILOT_ARDUPILOTMEGA,
                                                 0, 0, 0).pack(gimbal))
    assert not vehicle.is_connected()


def test_garbage_bytes_do_not_break_parser(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    vehicle.handle_bytes(b"\xfd\x05garbage\xfe\x00\x00")  # looks like a frame start; swallows the next frame
    fc.send_heartbeat()  # lost to the bad CRC (normal MAVLink resync behaviour)
    fc.send_heartbeat()
    assert vehicle.is_connected()


def test_auto_target_system() -> None:
    fc = FakeAutopilot()
    fc.mav.srcSystem = 42
    vehicle = Vehicle(MavlinkConfig(target_system=0), to_fc=fc.to_fc)
    fc.vehicle = vehicle
    fc.send_heartbeat()
    assert vehicle.target_system == 42 and vehicle.is_connected()


def test_arm_force_param_and_ack(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.send_heartbeat()
    res = vehicle.arm(force=True)
    assert res.accepted and res.result_name == "ACCEPTED"
    cmd = fc.commands(mavlink.MAV_CMD_COMPONENT_ARM_DISARM)[-1]
    assert cmd.param1 == 1 and cmd.param2 == FORCE_ARM_MAGIC
    assert (cmd.get_srcSystem(), cmd.get_srcComponent()) == (1, 191)
    assert (cmd.target_system, cmd.target_component) == (1, 1)
    assert vehicle.snapshot().armed


def test_rejected_command_collects_statustext(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.ack_results[mavlink.MAV_CMD_COMPONENT_ARM_DISARM] = mavlink.MAV_RESULT_FAILED
    fc.reject_text = "PreArm: GPS not healthy"
    res = vehicle.arm()
    assert not res.accepted and res.result_name == "FAILED"
    assert "PreArm: GPS not healthy" in res.statustexts


def test_command_timeout_and_retry(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.respond = False
    res = vehicle.set_mode("LOITER")
    assert res.timed_out and res.result_name == "TIMEOUT"
    sent = fc.commands(mavlink.MAV_CMD_DO_SET_MODE)
    assert [c.confirmation for c in sent] == [0, 1]  # one retry with confirmation incremented
    assert sent[0].param2 == 5  # LOITER custom mode


def test_ack_for_another_gcs_is_ignored(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.respond = False
    # an ACK addressed to the phone's GCS (255/190) must not satisfy our wait
    import threading

    def inject() -> None:
        fc.feed(fc.mav.command_ack_encode(mavlink.MAV_CMD_DO_SET_MODE, 0, 0, 0, 255, 190))

    threading.Timer(0.05, inject).start()
    assert vehicle.set_mode("RTL", timeout=0.3).timed_out


def test_mode_name_normalisation() -> None:
    assert normalize_mode_name("guided") == "GUIDED"
    assert normalize_mode_name("Alt Hold") == "ALT_HOLD"
    assert normalize_mode_name("pos-hold") == "POSHOLD"
    assert normalize_mode_name("smartrtl") == "SMART_RTL"
    assert normalize_mode_name("warp") is None
    with pytest.raises(ValueError):
        Vehicle(MavlinkConfig(), to_fc=lambda b: None).set_mode("warp")


def test_velocity_target_encoding(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    vehicle.send_velocity_body(1.5, 0.0, -0.25, math.radians(20))
    msg = fc.messages("SET_POSITION_TARGET_LOCAL_NED")[-1]
    assert msg.coordinate_frame == mavlink.MAV_FRAME_BODY_OFFSET_NED == 9
    assert msg.type_mask == VELOCITY_YAWRATE_TYPE_MASK == 1479
    assert (msg.vx, msg.vy) == pytest.approx((1.5, 0.0))
    assert msg.vz == pytest.approx(-0.25)
    assert msg.yaw_rate == pytest.approx(math.radians(20), rel=1e-5)
    assert (msg.target_system, msg.target_component) == (1, 1)


def test_companion_heartbeat_identity(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    vehicle.send_heartbeat()
    hb = fc.messages("HEARTBEAT")[-1]
    assert hb.type == mavlink.MAV_TYPE_ONBOARD_CONTROLLER
    assert hb.autopilot == mavlink.MAV_AUTOPILOT_INVALID
    assert (hb.get_srcSystem(), hb.get_srcComponent()) == (1, mavlink.MAV_COMP_ID_ONBOARD_COMPUTER)


def test_requests_streams_when_no_position(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.send_heartbeat()
    vehicle._maybe_request_streams()
    req = fc.messages("REQUEST_DATA_STREAM")
    assert len(req) == 1 and req[0].req_message_rate == 4 and req[0].start_stop == 1
    vehicle._maybe_request_streams()  # rate-limited
    assert len(fc.messages("REQUEST_DATA_STREAM")) == 1
