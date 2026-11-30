"""Camera fallback + MJPEG server (no camera hardware needed)."""

from __future__ import annotations

import pytest

cv2 = pytest.importorskip("cv2")

from fastapi.testclient import TestClient  # noqa: E402

from companion.camera import FrameHub, OverlayInfo, TestPatternSource  # noqa: E402
from companion.config import CameraConfig  # noqa: E402
from companion.stream import create_stream_app  # noqa: E402


class BrokenSource(TestPatternSource):
    name = "broken"

    def open(self) -> None:
        raise RuntimeError("no camera here")


@pytest.fixture
def hub():
    h = FrameHub(CameraConfig(backend="test", width=320, height=240, fps=30))
    h.start()
    frame, fid, _ = h.wait_for_frame(0, 3.0)
    assert frame is not None and fid > 0
    yield h
    h.stop()


def test_test_pattern_frame_shape() -> None:
    src = TestPatternSource(320, 240)
    src.open()
    frame = src.read()
    assert frame is not None and frame.shape == (240, 320, 3) and frame.dtype.name == "uint8"


def test_fallback_to_test_pattern_when_camera_fails() -> None:
    cfg = CameraConfig(width=160, height=120, fps=30)
    h = FrameHub(cfg, sources=[BrokenSource(160, 120), TestPatternSource(160, 120, note="(no camera)")])
    h.start()
    try:
        frame, fid, _ = h.wait_for_frame(0, 3.0)
        assert frame is not None and h.backend == "test"
        assert h.status()["backend"] == "test"
    finally:
        h.stop()


def test_jpeg_encoding_and_overlay(hub: FrameHub) -> None:
    jpeg, fid = hub.get_jpeg()
    assert jpeg is not None and jpeg[:2] == b"\xff\xd8" and jpeg[-2:] == b"\xff\xd9"
    calls = []

    def provider() -> OverlayInfo:
        calls.append(1)
        return OverlayInfo(box=(0.4, 0.3, 0.2, 0.4), label="person 0.90", status="FOLLOWING")

    hub.set_overlay_provider(provider)
    _, fid2 = hub.wait_jpeg(fid, 2.0)
    assert calls and fid2 != fid
    plain, _ = hub.get_jpeg(overlay=False)
    assert plain is not None


def test_mjpeg_stream_format(hub: FrameHub) -> None:
    client = TestClient(create_stream_app(hub))
    r = client.get("/stream.mjpeg", params={"max_frames": 3, "t": 12345})  # app adds cache-busting params
    assert r.status_code == 200
    assert r.headers["content-type"] == "multipart/x-mixed-replace; boundary=frame"
    assert "no-cache" in r.headers["cache-control"]
    body = r.content
    assert body.count(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ") == 3
    first = body.split(b"\r\n\r\n", 1)
    length = int(first[0].rsplit(b": ", 1)[1])
    assert first[1][:2] == b"\xff\xd8" and first[1][length - 2 : length] == b"\xff\xd9"


def test_snapshot_and_index(hub: FrameHub) -> None:
    client = TestClient(create_stream_app(hub))
    r = client.get("/snapshot.jpg")
    assert r.status_code == 200 and r.headers["content-type"] == "image/jpeg" and r.content[:2] == b"\xff\xd8"
    assert "/stream.mjpeg" in client.get("/").text
    assert client.get("/health").json()["camera"]["backend"] == "test"


def test_stream_without_camera_returns_503() -> None:
    client = TestClient(create_stream_app(None))
    r = client.get("/stream.mjpeg")
    assert r.status_code == 503 and r.json()["success"] is False
