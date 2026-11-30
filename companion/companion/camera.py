"""Camera capture with graceful fallback, plus a shared latest-frame hub.

Backends (``camera.backend``): ``picamera2`` (Pi camera via libcamera), ``opencv`` (USB/V4L2 via
``cv2.VideoCapture``) and ``test`` (generated pattern, no hardware). ``auto`` tries them in that order.
If an explicitly requested backend fails, the hub falls back to the test pattern so the MJPEG stream
keeps working and shows that no camera is available.
"""

from __future__ import annotations

import logging
import math
import threading
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Callable, Optional

import numpy as np

from .config import CameraConfig

try:  # OpenCV is needed for JPEG encoding, USB cameras and detection; optional for import.
    import cv2
except ImportError:  # pragma: no cover - exercised only without OpenCV
    cv2 = None  # type: ignore[assignment]

log = logging.getLogger(__name__)

BBox = tuple[float, float, float, float]  # normalized (x, y, w, h), top-left origin


# --------------------------------------------------------------------------------------------------
# Frame sources
# --------------------------------------------------------------------------------------------------
class FrameSource(ABC):
    name = "source"

    @abstractmethod
    def open(self) -> None: ...

    @abstractmethod
    def read(self) -> Optional[np.ndarray]:
        """Return a BGR uint8 frame (H x W x 3) or None if no frame is available."""

    def close(self) -> None:  # noqa: B027 - optional hook
        pass


class Picamera2Source(FrameSource):
    name = "picamera2"

    def __init__(self, width: int, height: int, fps: int) -> None:
        self.width, self.height, self.fps = width, height, fps
        self._cam = None

    def open(self) -> None:
        from picamera2 import Picamera2  # apt: python3-picamera2

        cam = Picamera2()
        # libcamera "RGB888" is B,G,R byte order in memory, i.e. exactly what OpenCV expects.
        config = cam.create_video_configuration(
            main={"size": (self.width, self.height), "format": "RGB888"},
            controls={"FrameRate": float(self.fps)},
        )
        cam.configure(config)
        cam.start()
        self._cam = cam

    def read(self) -> Optional[np.ndarray]:
        if self._cam is None:
            return None
        return self._cam.capture_array("main")

    def close(self) -> None:
        if self._cam is not None:
            try:
                self._cam.stop()
                self._cam.close()
            except Exception:  # noqa: BLE001
                pass
        self._cam = None


class OpenCVSource(FrameSource):
    name = "opencv"

    def __init__(self, index: int, width: int, height: int, fps: int) -> None:
        self.index, self.width, self.height, self.fps = index, width, height, fps
        self._cap = None

    def open(self) -> None:
        if cv2 is None:
            raise RuntimeError("OpenCV is not installed")
        cap = cv2.VideoCapture(self.index)
        if not cap.isOpened():
            cap.release()
            raise RuntimeError(f"cv2.VideoCapture({self.index}) could not be opened")
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, self.width)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, self.height)
        cap.set(cv2.CAP_PROP_FPS, self.fps)
        ok, _ = cap.read()
        if not ok:
            cap.release()
            raise RuntimeError(f"cv2.VideoCapture({self.index}) returned no frames")
        self._cap = cap

    def read(self) -> Optional[np.ndarray]:
        if self._cap is None:
            return None
        ok, frame = self._cap.read()
        return frame if ok else None

    def close(self) -> None:
        if self._cap is not None:
            self._cap.release()
        self._cap = None


class SyntheticTarget:
    """A deterministic moving "person" used with the test pattern and the ``synthetic`` detector.

    Lets the whole detect -> follow -> SET_POSITION_TARGET loop be exercised against SITL or a
    simulator without a camera. The target sweeps left/right, grows/shrinks, and disappears for
    3 s every 40 s (to exercise the target-lost behaviour).
    """

    def __init__(self, clock: Callable[[], float] = time.monotonic) -> None:
        self._clock = clock
        self._t0 = clock()

    def box_at(self, t: Optional[float] = None) -> Optional[BBox]:
        el = (self._clock() if t is None else t) - self._t0
        if el % 40.0 > 37.0:
            return None
        h = 0.35 + 0.15 * math.sin(2 * math.pi * el / 30.0)
        w = 0.3 * h
        cx = 0.5 + 0.3 * math.sin(2 * math.pi * el / 20.0)
        cy = 0.55
        return (cx - w / 2, cy - h / 2, w, h)


class TestPatternSource(FrameSource):
    """Generated colour-bar frame with a clock, a moving marker and (optionally) a synthetic person."""

    name = "test"
    __test__ = False  # not a pytest test class

    def __init__(self, width: int, height: int, target: Optional[SyntheticTarget] = None, note: str = "") -> None:
        self.width, self.height, self.target, self.note = width, height, target, note
        self._bg: Optional[np.ndarray] = None
        self._n = 0

    def open(self) -> None:
        colors = [(192, 192, 192), (0, 192, 192), (192, 192, 0), (0, 192, 0),
                  (192, 0, 192), (0, 0, 192), (192, 0, 0), (40, 40, 40)]  # BGR
        bg = np.zeros((self.height, self.width, 3), dtype=np.uint8)
        bar_w = max(1, self.width // len(colors))
        for i, c in enumerate(colors):
            bg[:, i * bar_w : (i + 1) * bar_w] = c
        bg[int(self.height * 0.8) :, :] = (30, 30, 30)
        self._bg = bg

    def read(self) -> Optional[np.ndarray]:
        if self._bg is None:
            self.open()
        assert self._bg is not None
        frame = self._bg.copy()
        self._n += 1
        x = int((self._n * 4) % self.width)
        frame[int(self.height * 0.82) : int(self.height * 0.86), max(0, x - 10) : x + 10] = (255, 255, 255)
        if self.target is not None:
            box = self.target.box_at()
            if box is not None:
                self._draw_person(frame, box)
        if cv2 is not None:
            text = time.strftime("%H:%M:%S") + f"  test pattern {self.note}".rstrip()
            cv2.putText(frame, text, (10, self.height - 12), cv2.FONT_HERSHEY_SIMPLEX, 0.5,
                        (255, 255, 255), 1, cv2.LINE_AA)
        return frame

    def _draw_person(self, frame: np.ndarray, box: BBox) -> None:
        x, y, w, h = box
        x0, y0 = int(x * self.width), int(y * self.height)
        x1, y1 = int((x + w) * self.width), int((y + h) * self.height)
        head = max(2, (x1 - x0) // 3)
        frame[max(0, y0 + 2 * head) : max(0, y1), max(0, x0) : max(0, x1)] = (60, 20, 20)
        cx = (x0 + x1) // 2
        frame[max(0, y0) : max(0, y0 + 2 * head), max(0, cx - head) : max(0, cx + head)] = (90, 140, 200)


def _source_candidates(cfg: CameraConfig, target: Optional[SyntheticTarget]) -> list[FrameSource]:
    backend = cfg.backend.lower()
    pi = Picamera2Source(cfg.width, cfg.height, cfg.fps)
    cv = OpenCVSource(cfg.device_index, cfg.width, cfg.height, cfg.fps)
    order: dict[str, list[FrameSource]] = {
        "auto": [pi, cv],
        "picamera2": [pi],
        "opencv": [cv],
        "test": [],
    }
    if backend not in order:
        raise ValueError(f"unknown camera backend {cfg.backend!r} (auto|picamera2|opencv|test)")
    note = "" if backend == "test" else "(no camera)"
    return order[backend] + [TestPatternSource(cfg.width, cfg.height, target, note=note)]


# --------------------------------------------------------------------------------------------------
# Frame hub
# --------------------------------------------------------------------------------------------------
@dataclass
class OverlayInfo:
    box: Optional[BBox]
    label: str = ""
    status: str = ""
    color: tuple[int, int, int] = (0, 255, 0)


class FrameHub:
    """Captures frames on a background thread; shares the latest frame and a cached JPEG."""

    def __init__(
        self,
        cfg: CameraConfig,
        sources: Optional[list[FrameSource]] = None,
        synthetic_target: Optional[SyntheticTarget] = None,
    ) -> None:
        self.cfg = cfg
        self._sources = sources if sources is not None else _source_candidates(cfg, synthetic_target)
        self._source: Optional[FrameSource] = None
        self._cond = threading.Condition()
        self._frame: Optional[np.ndarray] = None
        self._frame_id = 0
        self._frame_ts = 0.0
        self._jpeg_cache: dict[bool, tuple[int, bytes]] = {}
        self._jpeg_lock = threading.Lock()
        self._overlay_provider: Optional[Callable[[], Optional[OverlayInfo]]] = None
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._fps = 0.0
        self.error: Optional[str] = None

    # ----- lifecycle -----
    def start(self) -> None:
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="camera", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)
        if self._source is not None:
            self._source.close()

    @property
    def backend(self) -> Optional[str]:
        return self._source.name if self._source else None

    def _open_first(self) -> Optional[FrameSource]:
        for src in self._sources:
            try:
                src.open()
                log.info("camera backend: %s (%dx%d @ %d fps)", src.name, self.cfg.width, self.cfg.height, self.cfg.fps)
                return src
            except Exception as exc:  # noqa: BLE001 - ImportError, RuntimeError, libcamera errors...
                log.info("camera backend %s unavailable: %s", src.name, exc)
        return None

    def _loop(self) -> None:
        period = 1.0 / max(1, self.cfg.fps)
        failures = 0
        n, t_fps = 0, time.monotonic()
        while not self._stop.is_set():
            if self._source is None:
                self._source = self._open_first()
                if self._source is None:
                    self.error = "no camera backend available"
                    self._stop.wait(5.0)
                    continue
            t_start = time.monotonic()
            try:
                frame = self._source.read()
            except Exception as exc:  # noqa: BLE001
                log.warning("camera read failed: %s", exc)
                frame = None
            if frame is None:
                failures += 1
                if failures >= 30:
                    log.warning("camera %s stopped delivering frames; reopening", self._source.name)
                    self._source.close()
                    self._source = None
                    failures = 0
                self._stop.wait(0.1)
                continue
            failures = 0
            self.error = None
            if self.cfg.rotate_180:
                frame = np.ascontiguousarray(frame[::-1, ::-1])
            self._publish(frame)
            n += 1
            now = time.monotonic()
            if now - t_fps >= 2.0:
                self._fps = n / (now - t_fps)
                n, t_fps = 0, now
            self._stop.wait(max(0.0, period - (now - t_start)))

    def _publish(self, frame: np.ndarray) -> None:
        with self._cond:
            self._frame = frame
            self._frame_id += 1
            self._frame_ts = time.monotonic()
            self._cond.notify_all()

    # ----- consumers -----
    def latest(self) -> tuple[Optional[np.ndarray], int, float]:
        with self._cond:
            return self._frame, self._frame_id, self._frame_ts

    def wait_for_frame(self, last_id: int, timeout: float) -> tuple[Optional[np.ndarray], int, float]:
        """Block until a frame newer than ``last_id`` exists (or timeout)."""
        with self._cond:
            self._cond.wait_for(lambda: self._frame_id != last_id, timeout=timeout)
            return self._frame, self._frame_id, self._frame_ts

    def set_overlay_provider(self, provider: Optional[Callable[[], Optional[OverlayInfo]]]) -> None:
        self._overlay_provider = provider

    def get_jpeg(self, overlay: bool = True) -> tuple[Optional[bytes], int]:
        frame, fid, _ = self.latest()
        return self._encode(frame, fid, overlay)

    def wait_jpeg(self, last_id: int, timeout: float, overlay: bool = True) -> tuple[Optional[bytes], int]:
        frame, fid, _ = self.wait_for_frame(last_id, timeout)
        return self._encode(frame, fid, overlay)

    def _encode(self, frame: Optional[np.ndarray], fid: int, overlay: bool) -> tuple[Optional[bytes], int]:
        if frame is None or cv2 is None:
            return None, fid
        use_overlay = overlay and self.cfg.overlay and self._overlay_provider is not None
        with self._jpeg_lock:
            cached = self._jpeg_cache.get(use_overlay)
            if cached and cached[0] == fid:
                return cached[1], fid
        img = frame
        if use_overlay:
            info = self._overlay_provider() if self._overlay_provider else None
            if info is not None:
                img = frame.copy()
                draw_overlay(img, info)
        ok, buf = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), int(self.cfg.jpeg_quality)])
        if not ok:
            return None, fid
        data = buf.tobytes()
        with self._jpeg_lock:
            self._jpeg_cache[use_overlay] = (fid, data)
        return data, fid

    def status(self) -> dict[str, object]:
        _, fid, ts = self.latest()
        return {
            "backend": self.backend,
            "width": self.cfg.width,
            "height": self.cfg.height,
            "fps_target": self.cfg.fps,
            "fps_actual": round(self._fps, 1),
            "frames": fid,
            "last_frame_age": round(time.monotonic() - ts, 2) if fid else None,
            "error": self.error,
        }


def draw_overlay(img: np.ndarray, info: OverlayInfo) -> None:
    """Draw a tracking bbox + label + status line onto a BGR image in place."""
    if cv2 is None:
        return
    h, w = img.shape[:2]
    if info.box is not None:
        x, y, bw, bh = info.box
        p0 = (int(x * w), int(y * h))
        p1 = (int((x + bw) * w), int((y + bh) * h))
        cv2.rectangle(img, p0, p1, info.color, 2)
        if info.label:
            cv2.putText(img, info.label, (p0[0], max(12, p0[1] - 6)), cv2.FONT_HERSHEY_SIMPLEX, 0.5,
                        info.color, 1, cv2.LINE_AA)
        cv2.drawMarker(img, (w // 2, h // 2), (255, 255, 255), cv2.MARKER_CROSS, 16, 1)
    if info.status:
        cv2.putText(img, info.status, (10, 20), cv2.FONT_HERSHEY_SIMPLEX, 0.55, (0, 255, 255), 1, cv2.LINE_AA)
