"""Person detectors: OpenCV DNN MobileNet-SSD (Caffe) with a HOG fallback.

Model files are NOT committed; fetch them with ``scripts/download_models.sh``.
"""

from __future__ import annotations

import logging
import math
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Optional

import numpy as np

from .camera import SyntheticTarget
from .config import TrackingConfig, resolve_path

try:
    import cv2
except ImportError:  # pragma: no cover
    cv2 = None  # type: ignore[assignment]

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Detection:
    """A detected person. Coordinates are normalized to [0, 1] (top-left origin)."""

    x: float
    y: float
    w: float
    h: float
    confidence: float
    label: str = "person"

    @property
    def cx(self) -> float:
        return self.x + self.w / 2

    @property
    def cy(self) -> float:
        return self.y + self.h / 2

    @property
    def box(self) -> tuple[float, float, float, float]:
        return (self.x, self.y, self.w, self.h)

    def to_dict(self) -> dict[str, float]:
        return {"x": round(self.x, 4), "y": round(self.y, 4), "w": round(self.w, 4), "h": round(self.h, 4)}


class DetectorUnavailable(RuntimeError):
    pass


class Detector(ABC):
    name = "detector"
    available = True

    @abstractmethod
    def detect(self, frame: np.ndarray) -> list[Detection]: ...


def _clip01(v: float) -> float:
    return min(1.0, max(0.0, float(v)))


class MobileNetSSDDetector(Detector):
    """Caffe MobileNet-SSD (VOC, 21 classes) via ``cv2.dnn``. ~5-10 FPS at 300x300 on a Pi 4."""

    name = "mobilenet_ssd"
    PERSON_CLASS_ID = 15  # VOC: background, aeroplane, ..., person (15), ...

    def __init__(self, prototxt: str, caffemodel: str, confidence_threshold: float = 0.5) -> None:
        if cv2 is None:
            raise DetectorUnavailable("OpenCV is not installed")
        if not hasattr(cv2.dnn, "readNetFromCaffe"):
            raise DetectorUnavailable("this OpenCV build has no Caffe importer (OpenCV >= 5); use OpenCV 4.x")
        proto, model = resolve_path(prototxt), resolve_path(caffemodel)
        missing = [str(p) for p in (proto, model) if not p.is_file()]
        if missing:
            raise DetectorUnavailable(f"model files missing: {', '.join(missing)} (run scripts/download_models.sh)")
        self._net = cv2.dnn.readNetFromCaffe(str(proto), str(model))
        self.threshold = confidence_threshold

    def detect(self, frame: np.ndarray) -> list[Detection]:
        blob = cv2.dnn.blobFromImage(cv2.resize(frame, (300, 300)), 0.007843, (300, 300), 127.5)
        self._net.setInput(blob)
        out = self._net.forward()  # (1, 1, N, 7): [_, class, conf, x1, y1, x2, y2]
        dets: list[Detection] = []
        for i in range(out.shape[2]):
            conf = float(out[0, 0, i, 2])
            if int(out[0, 0, i, 1]) != self.PERSON_CLASS_ID or conf < self.threshold:
                continue
            x1, y1, x2, y2 = (_clip01(v) for v in out[0, 0, i, 3:7])
            if x2 - x1 <= 0.0 or y2 - y1 <= 0.0:
                continue
            dets.append(Detection(x1, y1, x2 - x1, y2 - y1, conf))
        return dets


class HogDetector(Detector):
    """OpenCV HOG + linear SVM people detector. Slower and less robust; no model download needed."""

    name = "hog"

    def __init__(self, confidence_threshold: float = 0.5, resize_width: int = 400) -> None:
        if cv2 is None:
            raise DetectorUnavailable("OpenCV is not installed")
        self._hog = cv2.HOGDescriptor()
        self._hog.setSVMDetector(cv2.HOGDescriptor_getDefaultPeopleDetector())
        self.threshold = confidence_threshold
        self.resize_width = resize_width

    def detect(self, frame: np.ndarray) -> list[Detection]:
        h, w = frame.shape[:2]
        scale = min(1.0, self.resize_width / float(w))
        small = cv2.resize(frame, (int(w * scale), int(h * scale))) if scale < 1.0 else frame
        sh, sw = small.shape[:2]
        rects, weights = self._hog.detectMultiScale(small, winStride=(8, 8), padding=(8, 8), scale=1.05)
        dets: list[Detection] = []
        for (rx, ry, rw, rh), weight in zip(rects, np.asarray(weights).reshape(-1)):
            conf = 1.0 - math.exp(-max(0.0, float(weight)))  # SVM margin -> (0, 1)
            if conf < self.threshold:
                continue
            dets.append(Detection(_clip01(rx / sw), _clip01(ry / sh), rw / sw, rh / sh, conf))
        return dets


class SyntheticDetector(Detector):
    """Reports the :class:`SyntheticTarget` drawn into the test pattern (for --sim / bench tests)."""

    name = "synthetic"

    def __init__(self, target: SyntheticTarget) -> None:
        self.target = target

    def detect(self, frame: np.ndarray) -> list[Detection]:
        box = self.target.box_at()
        return [] if box is None else [Detection(*box, confidence=0.9)]


class NullDetector(Detector):
    name = "none"
    available = False

    def __init__(self, reason: str = "no detector available") -> None:
        self.reason = reason

    def detect(self, frame: np.ndarray) -> list[Detection]:
        return []


def create_detector(cfg: TrackingConfig, synthetic_target: Optional[SyntheticTarget] = None) -> Detector:
    """Build the configured detector: ``auto`` = MobileNet-SSD, else HOG, else a NullDetector."""
    kind = cfg.detector.lower()
    if kind == "synthetic":
        return SyntheticDetector(synthetic_target or SyntheticTarget())
    if kind not in ("auto", "mobilenet_ssd", "hog"):
        raise ValueError(f"unknown detector {cfg.detector!r} (auto|mobilenet_ssd|hog|synthetic)")
    errors: list[str] = []
    if kind in ("auto", "mobilenet_ssd"):
        try:
            det = MobileNetSSDDetector(cfg.prototxt, cfg.caffemodel, cfg.confidence_threshold)
            log.info("person detector: MobileNet-SSD")
            return det
        except DetectorUnavailable as exc:
            errors.append(f"mobilenet_ssd: {exc}")
            log.warning("MobileNet-SSD unavailable (%s); falling back to HOG", exc)
    try:
        det2 = HogDetector(cfg.confidence_threshold)
        log.info("person detector: HOG")
        return det2
    except DetectorUnavailable as exc:
        errors.append(f"hog: {exc}")
    log.error("no person detector available: %s", "; ".join(errors))
    return NullDetector("; ".join(errors))


def iou(a: Detection, b: Detection) -> float:
    ax1, ay1, bx1, by1 = a.x + a.w, a.y + a.h, b.x + b.w, b.y + b.h
    iw = max(0.0, min(ax1, bx1) - max(a.x, b.x))
    ih = max(0.0, min(ay1, by1) - max(a.y, b.y))
    inter = iw * ih
    union = a.w * a.h + b.w * b.h - inter
    return inter / union if union > 0 else 0.0


def select_target(detections: list[Detection], previous: Optional[Detection]) -> Optional[Detection]:
    """Pick the person to follow: keep the previous target if it overlaps, else the most confident."""
    if not detections:
        return None
    if previous is not None:
        best = max(detections, key=lambda d: d.confidence * (1.0 + 2.0 * iou(d, previous)))
        return best
    return max(detections, key=lambda d: d.confidence)
