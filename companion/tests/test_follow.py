"""Follow-controller math and safety gating."""

from __future__ import annotations

import math

import pytest

from companion.config import TrackingConfig
from companion.detector import Detection, select_target
from companion.follow import (
    ControlState,
    FollowController,
    apply_deadband,
    compute_follow_command,
    desired_bbox_height,
    estimate_distance,
)

from .conftest import FakeClock, FakeVehicle

VFOV = 48.8


def det_at(cx: float = 0.5, h: float = 0.3, conf: float = 0.9) -> Detection:
    w = 0.3 * h
    return Detection(cx - w / 2, 0.5 - h / 2, w, h, conf)


@pytest.fixture
def cfg() -> TrackingConfig:
    return TrackingConfig()


# --------------------------------------------------------------------------- pure math
def test_deadband_is_continuous() -> None:
    assert apply_deadband(0.04, 0.05) == 0.0
    assert apply_deadband(-0.05, 0.05) == 0.0
    assert apply_deadband(0.15, 0.05) == pytest.approx(0.10)
    assert apply_deadband(-0.15, 0.05) == pytest.approx(-0.10)


def test_distance_and_bbox_height_round_trip() -> None:
    h = desired_bbox_height(5.0, 1.7, VFOV)
    assert 0.3 < h < 0.45
    assert estimate_distance(h, 1.7, VFOV) == pytest.approx(5.0, rel=1e-6)
    assert estimate_distance(0.0, 1.7, VFOV) == 999.0
    assert desired_bbox_height(0.1, 1.7, VFOV) == 0.95  # clamped


def test_centered_target_at_desired_size_gives_zero_command(cfg: TrackingConfig) -> None:
    target_h = 0.4
    cmd = compute_follow_command(det_at(0.5, target_h), target_h, cfg)
    assert cmd.is_zero


def test_small_offsets_inside_deadband_do_nothing(cfg: TrackingConfig) -> None:
    target_h = 0.4
    # offset (0.52-0.5)*2 = 0.04 < 0.05 deadband; size error 0.02/0.4 = 5% < 10% deadband
    cmd = compute_follow_command(det_at(0.52, target_h * 0.95), target_h, cfg)
    assert cmd.yaw_rate_deg == 0.0
    assert cmd.vx == 0.0


def test_yaw_direction_and_proportionality(cfg: TrackingConfig) -> None:
    right = compute_follow_command(det_at(0.6, 0.4), 0.4, cfg)
    left = compute_follow_command(det_at(0.4, 0.4), 0.4, cfg)
    assert right.yaw_rate_deg > 0  # target right of centre -> yaw clockwise (right)
    assert left.yaw_rate_deg == pytest.approx(-right.yaw_rate_deg)
    # offset 0.2, deadband 0.05 -> 0.15 * 60 deg/s = 9 deg/s
    assert right.yaw_rate_deg == pytest.approx(9.0)
    assert right.yaw_rate_rad == pytest.approx(math.radians(9.0))


def test_yaw_rate_is_clamped(cfg: TrackingConfig) -> None:
    cmd = compute_follow_command(det_at(0.999, 0.4), 0.4, cfg)
    assert cmd.yaw_rate_deg == pytest.approx(30.0)
    cmd = compute_follow_command(det_at(0.001, 0.4), 0.4, cfg)
    assert cmd.yaw_rate_deg == pytest.approx(-30.0)


def test_forward_speed_when_target_far_and_clamp(cfg: TrackingConfig) -> None:
    # half the desired size: rel error 0.5 -> (0.5-0.1)*2.0 = 0.8 m/s forward
    cmd = compute_follow_command(det_at(0.5, 0.2), 0.4, cfg)
    assert cmd.vx == pytest.approx(0.8)
    # tiny target: rel error ~1 -> 1.8 m/s (<= 2.0 max); with a higher gain it clamps at 2.0
    cfg.forward_gain = 10.0
    assert compute_follow_command(det_at(0.5, 0.01), 0.4, cfg).vx == pytest.approx(2.0)


def test_backward_speed_when_target_close_is_clamped(cfg: TrackingConfig) -> None:
    cmd = compute_follow_command(det_at(0.5, 0.95), 0.4, cfg)  # far too close
    assert cmd.vx == pytest.approx(-1.0)  # max_backward_speed
    cfg.max_backward_speed = 0.5
    assert compute_follow_command(det_at(0.5, 0.95), 0.4, cfg).vx == pytest.approx(-0.5)


def test_track_mode_only_yaws(cfg: TrackingConfig) -> None:
    cmd = compute_follow_command(det_at(0.8, 0.1), 0.4, cfg, mode="track")
    assert cmd.vx == 0.0 and cmd.yaw_rate_deg > 0


def test_altitude_hold_is_optional_and_clamped(cfg: TrackingConfig) -> None:
    d = det_at(0.5, 0.4)
    assert compute_follow_command(d, 0.4, cfg, relative_alt=10.0).vz == 0.0  # no height requested
    climb = compute_follow_command(d, 0.4, cfg, relative_alt=2.0, desired_height=10.0)
    assert climb.vz == pytest.approx(-0.5)  # NED: negative = up, clamped to max_climb_rate
    descend = compute_follow_command(d, 0.4, cfg, relative_alt=10.5, desired_height=10.0)
    assert descend.vz == pytest.approx(0.1)  # (0.5 - 0.3 deadband) * 0.5
    hold = compute_follow_command(d, 0.4, cfg, relative_alt=10.2, desired_height=10.0)
    assert hold.vz == 0.0


def test_no_detection_gives_zero(cfg: TrackingConfig) -> None:
    assert compute_follow_command(None, 0.4, cfg).is_zero


def test_select_target_prefers_previous_track() -> None:
    a = Detection(0.1, 0.1, 0.2, 0.5, 0.80)
    b = Detection(0.6, 0.1, 0.2, 0.5, 0.85)
    assert select_target([a, b], None) is b
    assert select_target([a, b], Detection(0.11, 0.1, 0.2, 0.5, 0.9)) is a
    assert select_target([], a) is None


# --------------------------------------------------------------------------- controller gating
def make_controller(cfg: TrackingConfig, clock: FakeClock, **state: object) -> tuple[FollowController, FakeVehicle]:
    vehicle = FakeVehicle(**state)
    return FollowController(cfg, vehicle, VFOV, clock=clock), vehicle


@pytest.mark.parametrize(
    "state, reason_prefix",
    [
        ({"armed": False}, "vehicle_not_armed"),
        ({"mode": "LOITER"}, "vehicle_not_in_guided"),
        ({"connected": False}, "vehicle_not_connected"),
        ({"relative_alt": 0.5}, "altitude_below"),
        ({"relative_alt": None}, "altitude_unknown"),
    ],
)
def test_no_commands_unless_armed_guided_and_airborne(
    cfg: TrackingConfig, clock: FakeClock, state: dict, reason_prefix: str
) -> None:
    ctl, vehicle = make_controller(cfg, clock, **state)
    ctl.start()
    ctl.update_detection(det_at(0.9, 0.1), clock())
    for _ in range(5):
        assert ctl.tick() is None
        clock.advance(0.1)
    assert vehicle.velocity == []
    assert vehicle.modes == []  # never changes mode (no arming / takeoff / GUIDED switch)
    st = ctl.status()
    assert st["status"] == "tracking_active"
    assert st["control_state"] == "standby"
    assert str(st["standby_reason"]).startswith(reason_prefix)


def test_engages_when_ready_and_sends_velocity(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock, armed=False)
    ctl.start(distance=5.0)
    ctl.update_detection(det_at(0.75, 0.2), clock())
    assert ctl.tick() is None  # standby: not armed
    vehicle.state.armed = True
    ctl.update_detection(det_at(0.75, 0.2), clock())
    cmd = ctl.tick()
    assert cmd is not None and ctl.engaged
    vx, vy, vz, yaw_rate = vehicle.velocity[-1]
    assert vx > 0 and vy == 0 and vz == 0 and yaw_rate > 0
    st = ctl.status()
    assert st["status"] == "tracking_active" and st["control_state"] == "following"
    assert st["target_detected"] is True and st["confidence"] == pytest.approx(0.9)
    assert st["target_distance"] == pytest.approx(estimate_distance(0.2, 1.7, VFOV), abs=0.01)


def test_mode_change_away_from_guided_stops_immediately(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(det_at(0.7, 0.2), clock())
    assert ctl.tick() is not None
    sent = len(vehicle.velocity)
    vehicle.state.mode = "LOITER"  # pilot takes over with the RC mode switch
    clock.advance(0.1)
    ctl.update_detection(det_at(0.7, 0.2), clock())
    assert ctl.tick() is None
    assert len(vehicle.velocity) == sent  # nothing more sent
    assert not ctl.active
    st = ctl.status()
    assert st["status"] == "idle" and st["reason"] == "mode_changed"
    # even if GUIDED comes back, tracking stays stopped until restarted
    vehicle.state.mode = "GUIDED"
    assert ctl.tick() is None and len(vehicle.velocity) == sent


def test_disarm_and_link_loss_stop_tracking(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(det_at(), clock())
    ctl.tick()
    vehicle.state.armed = False
    assert ctl.tick() is None and ctl.reason == "disarmed"

    ctl2, vehicle2 = make_controller(cfg, clock)
    ctl2.start()
    ctl2.update_detection(det_at(), clock())
    ctl2.tick()
    vehicle2.state.connected = False
    assert ctl2.tick() is None
    assert ctl2.status()["status"] == "error" and ctl2.reason == "link_lost"


def test_lost_target_hovers_then_switches_to_loiter(cfg: TrackingConfig, clock: FakeClock) -> None:
    cfg.lost_timeout_s = 2.0
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(det_at(0.8, 0.2), clock())
    assert not ctl.tick().is_zero  # following
    # target disappears
    ctl.update_detection(None, clock())
    for _ in range(19):  # 1.9 s of ticks at 10 Hz
        clock.advance(0.1)
        cmd = ctl.tick()
        assert cmd is not None and cmd.is_zero  # zero velocity = hover
    assert vehicle.velocity[-1] == (0.0, 0.0, 0.0, 0.0)
    st = ctl.status()
    assert st["status"] == "target_lost" and st["control_state"] == "searching" and ctl.active
    assert vehicle.modes == []
    clock.advance(0.2)
    ctl.tick()  # > 2.0 s lost
    assert vehicle.modes == ["LOITER"]
    assert not ctl.active
    st = ctl.status()
    assert st["status"] == "target_lost" and st["reason"] == "target_lost_timeout"
    assert ctl.tick() is None  # nothing further


def test_stale_detection_counts_as_lost(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(det_at(0.9, 0.1), clock())
    clock.advance(cfg.detection_timeout_s + 0.1)  # detector stalled
    cmd = ctl.tick()
    assert cmd is not None and cmd.is_zero
    assert ctl.status()["target_detected"] is False


def test_reacquire_resets_lost_timer(cfg: TrackingConfig, clock: FakeClock) -> None:
    cfg.lost_timeout_s = 1.0
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(None, clock())
    ctl.tick()
    clock.advance(0.8)
    ctl.update_detection(det_at(0.7, 0.2), clock())
    assert not ctl.tick().is_zero
    ctl.update_detection(None, clock())
    clock.advance(0.8)
    ctl.tick()
    assert ctl.active and vehicle.modes == []


def test_user_stop_sends_single_zero_and_status_idle(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock)
    ctl.start()
    ctl.update_detection(det_at(0.8, 0.2), clock())
    ctl.tick()
    clock.advance(3.0)
    assert ctl.status()["tracking_duration"] == pytest.approx(3.0)
    ctl.stop()
    assert vehicle.velocity[-1] == (0.0, 0.0, 0.0, 0.0)
    st = ctl.status()
    assert st["status"] == "idle" and st["reason"] == "user_requested" and st["tracking_duration"] == 0.0
    n = len(vehicle.velocity)
    assert ctl.tick() is None and len(vehicle.velocity) == n


def test_stop_while_standby_sends_nothing(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, vehicle = make_controller(cfg, clock, mode="LOITER")
    ctl.start()
    ctl.tick()
    ctl.stop()
    assert vehicle.velocity == []


def test_invalid_mode_rejected(cfg: TrackingConfig, clock: FakeClock) -> None:
    ctl, _ = make_controller(cfg, clock)
    with pytest.raises(ValueError):
        ctl.start(mode="orbit")
    assert ctl.state == ControlState.IDLE
