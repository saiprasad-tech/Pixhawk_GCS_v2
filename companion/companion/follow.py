"""Follow controller: bounding box -> body-frame velocity + yaw rate, with strict safety gating.

Safety rules (enforced in :meth:`FollowController.tick`):

* Commands are only sent while the vehicle is connected, ARMED, in GUIDED mode and at least
  ``min_engage_altitude_m`` above home. The controller never arms, takes off or changes into GUIDED.
* Once engaged, if the pilot leaves GUIDED, the vehicle disarms or the link is lost, tracking stops
  immediately and no further commands are sent.
* Target missing (or detection older than ``detection_timeout_s``) -> zero velocity (hover).
* Target missing for ``lost_timeout_s`` -> switch to ``lost_mode`` (LOITER) and stop tracking.
* All outputs are clamped (default 2.0 m/s forward, 1.0 m/s backward, 30 deg/s yaw, 0.5 m/s climb).
"""

from __future__ import annotations

import logging
import math
import threading
import time
from dataclasses import dataclass
from enum import Enum
from typing import Callable, Optional

from .config import TrackingConfig
from .detector import Detection
from .vehicle import VehicleLike, VehicleState

log = logging.getLogger(__name__)

GUIDED = "GUIDED"
FOLLOW_MODES = ("follow", "track")  # follow = yaw + distance keeping, track = yaw only


@dataclass(frozen=True)
class FollowCommand:
    vx: float = 0.0  # forward, m/s (body frame)
    vy: float = 0.0  # right, m/s
    vz: float = 0.0  # down, m/s (NED: negative = climb)
    yaw_rate_deg: float = 0.0  # deg/s, positive = clockwise (turn right)

    @property
    def yaw_rate_rad(self) -> float:
        return math.radians(self.yaw_rate_deg)

    @property
    def is_zero(self) -> bool:
        return self.vx == 0.0 and self.vy == 0.0 and self.vz == 0.0 and self.yaw_rate_deg == 0.0

    def to_dict(self) -> dict[str, float]:
        return {
            "vx": round(self.vx, 3),
            "vy": round(self.vy, 3),
            "vz": round(self.vz, 3),
            "yaw_rate_deg": round(self.yaw_rate_deg, 2),
        }


ZERO_COMMAND = FollowCommand()


def clamp(value: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, value))


def apply_deadband(error: float, deadband: float) -> float:
    """Zero inside the deadband; outside it, shift toward zero so the output is continuous."""
    if abs(error) <= deadband:
        return 0.0
    return error - math.copysign(deadband, error)


def desired_bbox_height(distance_m: float, person_height_m: float, vfov_deg: float) -> float:
    """Normalized bbox height of a person of ``person_height_m`` at ``distance_m`` (pinhole model)."""
    frac = person_height_m / (2.0 * distance_m * math.tan(math.radians(vfov_deg) / 2.0))
    return clamp(frac, 0.05, 0.95)


def estimate_distance(bbox_h: float, person_height_m: float, vfov_deg: float) -> float:
    """Inverse of :func:`desired_bbox_height`; capped at 999 m."""
    if bbox_h <= 1e-3:
        return 999.0
    return min(999.0, person_height_m / (2.0 * bbox_h * math.tan(math.radians(vfov_deg) / 2.0)))


def compute_follow_command(
    det: Optional[Detection],
    target_h: float,
    cfg: TrackingConfig,
    *,
    mode: str = "follow",
    relative_alt: Optional[float] = None,
    desired_height: Optional[float] = None,
) -> FollowCommand:
    """Proportional controller. Pure function (no I/O), so it is unit-tested directly."""
    if det is None:
        return ZERO_COMMAND
    # Yaw from horizontal offset: -1 (left edge) .. +1 (right edge). Right -> positive (clockwise) yaw.
    offset = clamp((det.cx - 0.5) * 2.0, -1.0, 1.0)
    yaw = clamp(
        cfg.yaw_gain_deg_s * apply_deadband(offset, cfg.yaw_deadband),
        -cfg.max_yaw_rate_deg_s,
        cfg.max_yaw_rate_deg_s,
    )
    # Forward speed from relative size error: person smaller than desired -> too far -> move forward.
    vx = 0.0
    if mode == "follow" and target_h > 0:
        size_error = (target_h - det.h) / target_h
        vx = clamp(
            cfg.forward_gain * apply_deadband(size_error, cfg.size_deadband),
            -cfg.max_backward_speed,
            cfg.max_forward_speed,
        )
    # Optional altitude hold (only when a follow height was requested and altitude is known).
    vz = 0.0
    if desired_height is not None and relative_alt is not None:
        climb = clamp(
            cfg.altitude_gain * apply_deadband(desired_height - relative_alt, cfg.altitude_deadband_m),
            -cfg.max_climb_rate,
            cfg.max_climb_rate,
        )
        vz = -climb if climb else 0.0
    return FollowCommand(vx=vx + 0.0, vz=vz, yaw_rate_deg=yaw + 0.0)


class ControlState(str, Enum):
    IDLE = "idle"  # not tracking
    STANDBY = "standby"  # tracking requested; waiting for armed + GUIDED + airborne
    FOLLOWING = "following"  # engaged, target visible, sending velocity commands
    SEARCHING = "searching"  # engaged, target lost: hovering (zero velocity)


class FollowController:
    """State machine around :func:`compute_follow_command`. Thread-safe; clock injectable for tests."""

    def __init__(
        self,
        cfg: TrackingConfig,
        vehicle: VehicleLike,
        vfov_deg: float,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self.cfg = cfg
        self.vehicle = vehicle
        self.vfov_deg = vfov_deg
        self._clock = clock
        self._lock = threading.RLock()
        self.active = False
        self.engaged = False
        self.mode = "follow"
        self.distance = cfg.default_distance_m
        self.height: Optional[float] = None
        self.target_h = desired_bbox_height(self.distance, cfg.person_height_m, vfov_deg)
        self.state = ControlState.IDLE
        self.status_value = "idle"
        self.reason: Optional[str] = None
        self.standby_reason: Optional[str] = None
        self.last_command = ZERO_COMMAND
        self._start_time: Optional[float] = None
        self._engaged_time: Optional[float] = None
        self._last_seen: Optional[float] = None
        self._detection: Optional[Detection] = None
        self._detection_time: Optional[float] = None

    # ------------------------------------------------------------------ control API
    def start(self, mode: str = "follow", distance: Optional[float] = None, height: Optional[float] = None) -> None:
        if mode not in FOLLOW_MODES:
            raise ValueError(f"mode must be one of {', '.join(FOLLOW_MODES)}")
        with self._lock:
            self.mode = mode
            self.distance = float(distance) if distance is not None else self.cfg.default_distance_m
            self.height = float(height) if height is not None else None
            self.target_h = desired_bbox_height(self.distance, self.cfg.person_height_m, self.vfov_deg)
            if not self.active:
                self._start_time = self._clock()
                self.engaged = False
                self.state = ControlState.STANDBY
                self._last_seen = None
            self.active = True
            self.status_value = "tracking_active"
            self.reason = None
        log.info("tracking started: mode=%s distance=%.1fm height=%s", mode, self.distance, self.height)

    def stop(self, reason: str = "user_requested") -> None:
        with self._lock:
            was_engaged = self.engaged
            self._deactivate(reason, "idle")
            if was_engaged:
                self._send(ZERO_COMMAND)  # leave the vehicle hovering in GUIDED
        log.info("tracking stopped: %s", reason)

    def update_detection(self, det: Optional[Detection], timestamp: float) -> None:
        with self._lock:
            self._detection = det
            self._detection_time = timestamp

    # ------------------------------------------------------------------ internals
    def _deactivate(self, reason: str, status: str) -> None:
        self.active = False
        self.engaged = False
        self.state = ControlState.IDLE
        self.status_value = status
        self.reason = reason
        self.standby_reason = None
        self._start_time = None
        self._detection = None
        self.last_command = ZERO_COMMAND

    def _ready(self, snap: VehicleState) -> tuple[bool, Optional[str]]:
        if not snap.connected:
            return False, "vehicle_not_connected"
        if not snap.armed:
            return False, "vehicle_not_armed"
        if snap.mode != GUIDED:
            return False, f"vehicle_not_in_guided (mode {snap.mode})"
        if snap.relative_alt is None:
            return False, "altitude_unknown"
        if snap.relative_alt < self.cfg.min_engage_altitude_m:
            return False, f"altitude_below_{self.cfg.min_engage_altitude_m:g}m"
        return True, None

    def _fresh_detection(self, now: float) -> Optional[Detection]:
        if self._detection is None or self._detection_time is None:
            return None
        if now - self._detection_time > self.cfg.detection_timeout_s:
            return None
        return self._detection

    def _send(self, cmd: FollowCommand) -> None:
        self.vehicle.send_velocity_body(cmd.vx, cmd.vy, cmd.vz, cmd.yaw_rate_rad)

    def tick(self) -> Optional[FollowCommand]:
        """Run one control step. Returns the command sent, or None if nothing was sent."""
        now = self._clock()
        action: Optional[str] = None
        cmd: Optional[FollowCommand] = None
        with self._lock:
            if not self.active:
                return None
            snap = self.vehicle.snapshot()
            if self.engaged:
                if not snap.connected:
                    log.error("tracking stopped: lost link to flight controller")
                    self._deactivate("link_lost", "error")
                    return None
                if not snap.armed:
                    log.warning("tracking stopped: vehicle disarmed")
                    self._deactivate("disarmed", "idle")
                    return None
                if snap.mode != GUIDED:
                    log.warning("tracking stopped: pilot changed mode to %s", snap.mode)
                    self._deactivate("mode_changed", "idle")
                    return None
            else:
                ready, why = self._ready(snap)
                if not ready:
                    self.state = ControlState.STANDBY
                    self.standby_reason = why
                    return None
                self.engaged = True
                self.standby_reason = None
                self._engaged_time = now
                self._last_seen = None
                log.info("follow controller engaged (armed, GUIDED, %.1f m)", snap.relative_alt or 0.0)

            det = self._fresh_detection(now)
            if det is not None:
                self._last_seen = now
                cmd = compute_follow_command(
                    det, self.target_h, self.cfg, mode=self.mode,
                    relative_alt=snap.relative_alt, desired_height=self.height,
                )
                self.state = ControlState.FOLLOWING
                self.status_value = "tracking_active"
                action = "send"
            else:
                since = self._last_seen if self._last_seen is not None else self._engaged_time
                lost_for = now - (since if since is not None else now)
                if lost_for >= self.cfg.lost_timeout_s:
                    log.warning("target lost for %.1fs: switching to %s", lost_for, self.cfg.lost_mode)
                    self._deactivate("target_lost_timeout", "target_lost")
                    cmd, action = ZERO_COMMAND, "lost"
                else:
                    self.state = ControlState.SEARCHING
                    self.status_value = "target_lost"
                    cmd, action = ZERO_COMMAND, "send"
            self.last_command = cmd
            # Sent under the lock so a concurrent stop() can never be followed by a stale command.
            self._send(cmd)

        # The (blocking) mode change happens outside the lock so status() never waits on a COMMAND_ACK.
        if action == "lost":
            result = self.vehicle.set_mode(self.cfg.lost_mode)
            if not result.accepted:
                log.error("switch to %s failed: %s", self.cfg.lost_mode, result.result_name)
        return cmd

    # ------------------------------------------------------------------ status
    def status(self) -> dict[str, object]:
        now = self._clock()
        with self._lock:
            det = self._fresh_detection(now) if self.active else None
            distance = estimate_distance(det.h, self.cfg.person_height_m, self.vfov_deg) if det else 0.0
            return {
                "status": self.status_value,
                "mode": self.mode,
                "target_detected": det is not None,
                "target_distance": round(distance, 2),
                "confidence": round(det.confidence, 3) if det else 0.0,
                "tracking_duration": round(now - self._start_time, 1) if self._start_time is not None else 0.0,
                "active": self.active,
                "control_state": self.state.value,
                "standby_reason": self.standby_reason,
                "reason": self.reason,
                "desired_distance": self.distance,
                "follow_height": self.height,
                "bbox": det.to_dict() if det else None,
                "command": self.last_command.to_dict(),
            }

    def current_detection(self) -> Optional[Detection]:
        with self._lock:
            return self._fresh_detection(self._clock())
