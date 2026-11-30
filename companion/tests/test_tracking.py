"""End-to-end tracking: test-pattern camera -> detector thread -> control thread -> MAVLink to a fake FC."""

from __future__ import annotations

import time

import numpy as np
import pytest
from pymavlink.dialects.v20 import ardupilotmega as mavlink

from companion.camera import FrameHub, SyntheticTarget
from companion.config import CameraConfig, TrackingConfig
from companion.detector import Detection, Detector, SyntheticDetector
from companion.tracking import TrackingManager
from companion.vehicle import Vehicle

from .conftest import FakeAutopilot


class RightOfCentre(Detector):
    name = "fixed"

    def detect(self, frame: np.ndarray) -> list[Detection]:
        return [Detection(0.75, 0.4, 0.06, 0.2, 0.88)]  # cx 0.78, small -> yaw right + forward


def wait_until(pred, fc: FakeAutopilot, timeout: float = 3.0) -> bool:
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        fc.send_heartbeat()  # keep the link "alive"
        if pred():
            return True
        time.sleep(0.05)
    return pred()


def velocity_msgs(fc: FakeAutopilot) -> list:
    return fc.messages("SET_POSITION_TARGET_LOCAL_NED")


def test_follow_loop_end_to_end_and_pilot_override(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.set_state(armed=True, mode="GUIDED")
    fc.send_telemetry(relative_alt=10.0)
    hub = FrameHub(CameraConfig(backend="test", fps=30))
    tracking = TrackingManager(TrackingConfig(), vehicle, hub, RightOfCentre(), vfov_deg=48.8)
    hub.start()
    tracking.start_threads()
    try:
        result = tracking.start(mode="follow", distance=5.0)
        assert result["status"] == "tracking_started"
        assert wait_until(lambda: len(velocity_msgs(fc)) >= 3, fc)
        msg = velocity_msgs(fc)[-1]
        assert msg.coordinate_frame == mavlink.MAV_FRAME_BODY_OFFSET_NED and msg.type_mask == 1479
        assert msg.vx > 0 and msg.yaw_rate > 0
        assert msg.vx <= 2.0 + 1e-6 and msg.yaw_rate <= np.radians(30) + 1e-6
        st = tracking.status()
        assert st["status"] == "tracking_active" and st["control_state"] == "following"
        assert st["target_detected"] and st["confidence"] == pytest.approx(0.88)

        # Overlay is drawn on the MJPEG frames while tracking.
        info = tracking.overlay()
        assert info is not None and info.box is not None and "person" in info.label
        jpeg, _ = hub.get_jpeg()
        assert jpeg is not None and jpeg[:2] == b"\xff\xd8"

        # Pilot flips the RC mode switch to LOITER -> tracking stops, no more velocity commands.
        fc.set_state(armed=True, mode="LOITER")
        assert wait_until(lambda: tracking.status()["status"] == "idle", fc)
        assert tracking.status()["reason"] == "mode_changed"
        n = len(velocity_msgs(fc))
        time.sleep(0.35)
        assert len(velocity_msgs(fc)) == n
        assert fc.commands(mavlink.MAV_CMD_DO_SET_MODE) == []  # controller never changed mode itself
    finally:
        tracking.shutdown()
        hub.stop()


def test_lost_target_switches_to_loiter(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    vehicle, fc = fc_vehicle
    fc.set_state(armed=True, mode="GUIDED")
    fc.send_telemetry(relative_alt=8.0)
    cfg = TrackingConfig(lost_timeout_s=0.6)

    class Nobody(Detector):
        name = "nobody"

        def detect(self, frame: np.ndarray) -> list[Detection]:
            return []

    hub = FrameHub(CameraConfig(backend="test", fps=30))
    tracking = TrackingManager(cfg, vehicle, hub, Nobody(), vfov_deg=48.8)
    hub.start()
    tracking.start_threads()
    try:
        tracking.start()
        assert wait_until(lambda: tracking.status()["reason"] == "target_lost_timeout", fc)
        zero = velocity_msgs(fc)
        assert zero and all(m.vx == 0 and m.vy == 0 and m.vz == 0 and m.yaw_rate == 0 for m in zero)
        set_mode = fc.commands(mavlink.MAV_CMD_DO_SET_MODE)
        assert len(set_mode) == 1 and set_mode[0].param2 == 5  # LOITER
        assert vehicle.snapshot().mode == "LOITER"
        assert tracking.status()["status"] == "target_lost"
    finally:
        tracking.shutdown()
        hub.stop()


def test_synthetic_target_detector_matches_pattern() -> None:
    t = [0.0]
    target = SyntheticTarget(clock=lambda: t[0])
    det = SyntheticDetector(target)
    dets = det.detect(np.zeros((10, 10, 3), np.uint8))
    assert len(dets) == 1 and 0.0 < dets[0].cx < 1.0
    t[0] = 38.0  # inside the 3 s "disappeared" window
    assert det.detect(np.zeros((10, 10, 3), np.uint8)) == []
