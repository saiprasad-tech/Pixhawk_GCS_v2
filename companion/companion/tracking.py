"""Tracking manager: camera frames -> detector -> FollowController, on two threads.

* detection thread: runs the detector on each new frame (rate-limited to ``detect_max_hz``) while
  tracking is active, and hands the selected target to the controller with the frame timestamp.
* control thread: calls :meth:`FollowController.tick` at ``control_hz`` (default 10 Hz), so velocity
  commands keep flowing (or zero velocity while the target is lost) even if detection is slower.
"""

from __future__ import annotations

import logging
import threading
import time
from typing import Optional

from .camera import FrameHub, OverlayInfo
from .config import TrackingConfig
from .detector import Detection, Detector, select_target
from .follow import ControlState, FollowController, estimate_distance
from .vehicle import VehicleLike

log = logging.getLogger(__name__)


class TrackingUnavailable(RuntimeError):
    """Tracking cannot run (camera disabled or no detector)."""


class TrackingManager:
    def __init__(
        self,
        cfg: TrackingConfig,
        vehicle: VehicleLike,
        hub: Optional[FrameHub],
        detector: Detector,
        vfov_deg: float,
    ) -> None:
        self.cfg = cfg
        self.hub = hub
        self.detector = detector
        self.vfov_deg = vfov_deg
        self.controller = FollowController(cfg, vehicle, vfov_deg)
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._last_target: Optional[Detection] = None
        self._detect_fps = 0.0
        self._error: Optional[str] = None
        if hub is not None:
            hub.set_overlay_provider(self.overlay)

    # ------------------------------------------------------------------ lifecycle
    def start_threads(self) -> None:
        self._stop.clear()
        for target, name in ((self._detect_loop, "tracking-detect"), (self._control_loop, "tracking-control")):
            t = threading.Thread(target=target, name=name, daemon=True)
            t.start()
            self._threads.append(t)

    def shutdown(self) -> None:
        if self.controller.active:
            self.controller.stop("shutdown")
        self._stop.set()
        for t in self._threads:
            t.join(timeout=2.0)
        self._threads.clear()

    # ------------------------------------------------------------------ public API
    def validate(self, mode: str, distance: Optional[float], height: Optional[float]) -> None:
        if mode not in ("follow", "track"):
            raise ValueError("mode must be 'follow' or 'track'")
        if distance is not None and not (self.cfg.min_distance_m <= distance <= self.cfg.max_distance_m):
            raise ValueError(
                f"distance must be between {self.cfg.min_distance_m:g} and {self.cfg.max_distance_m:g} m"
            )
        if height is not None and not (self.cfg.min_follow_height_m <= height <= self.cfg.max_follow_height_m):
            raise ValueError(
                f"height must be between {self.cfg.min_follow_height_m:g} and {self.cfg.max_follow_height_m:g} m"
            )

    def start(self, mode: str = "follow", distance: Optional[float] = None, height: Optional[float] = None) -> dict:
        self.validate(mode, distance, height)
        if self.hub is None:
            raise TrackingUnavailable("camera is disabled")
        if not self.detector.available:
            raise TrackingUnavailable(f"no person detector available: {getattr(self.detector, 'reason', '')}")
        self.controller.start(mode, distance, height)
        status = self.controller.status()
        message = (
            "Tracking engaged"
            if self.controller.engaged
            else "Tracking started; the drone will only move once it is armed, in GUIDED mode and airborne"
        )
        return {
            "status": "tracking_started",
            "mode": mode,
            "target_distance": self.controller.distance,
            "follow_height": height,
            "control_state": status["control_state"],
            "detector": self.detector.name,
            "message": message,
        }

    def stop(self, reason: str = "user_requested") -> dict:
        self.controller.stop(reason)
        return {"status": "tracking_stopped", "reason": reason}

    def status(self) -> dict:
        s = self.controller.status()
        s["detector"] = self.detector.name
        s["detection_fps"] = round(self._detect_fps, 1) if self.controller.active else 0.0
        s["available"] = self.hub is not None and self.detector.available
        if self._error and self.controller.active:
            s["status"] = "error"
            s["error"] = self._error
        return s

    def overlay(self) -> Optional[OverlayInfo]:
        ctl = self.controller
        if not ctl.active:
            return None
        det = ctl.current_detection()
        cmd = ctl.last_command
        state = ctl.state
        color = {ControlState.FOLLOWING: (0, 255, 0), ControlState.SEARCHING: (0, 0, 255)}.get(state, (0, 255, 255))
        label = ""
        if det is not None:
            dist = estimate_distance(det.h, self.cfg.person_height_m, self.vfov_deg)
            label = f"person {det.confidence:.2f} ~{dist:.1f}m"
        text = f"{state.value.upper()} vx={cmd.vx:+.1f} yaw={cmd.yaw_rate_deg:+.0f}"
        if state == ControlState.STANDBY and ctl.standby_reason:
            text = f"STANDBY: {ctl.standby_reason}"
        return OverlayInfo(box=det.box if det else None, label=label, status=text, color=color)

    # ------------------------------------------------------------------ threads
    def _detect_loop(self) -> None:
        last_id = 0
        min_period = 1.0 / max(self.cfg.detect_max_hz, 0.1)
        n, t_fps = 0, time.monotonic()
        while not self._stop.is_set():
            if not self.controller.active or self.hub is None:
                self._last_target = None
                self._error = None
                self._stop.wait(0.1)
                continue
            frame, fid, ts = self.hub.wait_for_frame(last_id, 0.5)
            if frame is None or fid == last_id:
                continue
            last_id = fid
            t0 = time.monotonic()
            try:
                dets = self.detector.detect(frame)
                self._error = None
            except Exception as exc:  # noqa: BLE001
                if self._error != str(exc):
                    log.exception("detector failed")
                self._error = str(exc)
                dets = []
            target = select_target(dets, self._last_target)
            self._last_target = target
            self.controller.update_detection(target, ts)
            n += 1
            now = time.monotonic()
            if now - t_fps >= 2.0:
                self._detect_fps = n / (now - t_fps)
                n, t_fps = 0, now
            self._stop.wait(max(0.0, min_period - (now - t0)))

    def _control_loop(self) -> None:
        period = 1.0 / max(self.cfg.control_hz, 1.0)
        next_t = time.monotonic()
        while not self._stop.is_set():
            try:
                self.controller.tick()
            except Exception:  # noqa: BLE001
                log.exception("follow controller tick failed")
            next_t += period
            delay = next_t - time.monotonic()
            if delay < 0:
                next_t = time.monotonic()
                delay = 0.0
            self._stop.wait(delay)
