"""HTTP API per PI_API_SPEC.md, exercised with FastAPI's TestClient and a fake autopilot."""

from __future__ import annotations

import re
from types import SimpleNamespace
from typing import Any, Optional

import numpy as np
import pytest
from fastapi.testclient import TestClient
from pymavlink.dialects.v20 import ardupilotmega as mavlink

from companion.api import AppContext, create_app
from companion.camera import FrameHub
from companion.config import Config
from companion.detector import Detection, Detector
from companion.tracking import TrackingManager
from companion.vehicle import Vehicle
from companion.wifi import WifiManager

from .conftest import FakeAutopilot

TS = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")


class StaticDetector(Detector):
    name = "static"

    def __init__(self, det: Optional[Detection] = None) -> None:
        self.det = det

    def detect(self, frame: np.ndarray) -> list[Detection]:
        return [self.det] if self.det else []


def build(vehicle: Vehicle, fc: FakeAutopilot, camera: bool = True, **api_overrides: Any) -> SimpleNamespace:
    cfg = Config()
    cfg.mavlink.command_timeout = 0.4
    cfg.wifi.apply_delay_s = 0.0
    cfg.camera.backend = "test"
    for k, v in api_overrides.items():
        setattr(cfg.api, k, v)
    wifi = WifiManager(cfg.wifi, dry_run=True)
    hub = FrameHub(cfg.camera) if camera else None  # not started: API tests don't need frames
    tracking = TrackingManager(cfg.tracking, vehicle, hub, StaticDetector(), cfg.camera.vfov_deg)
    ctx = AppContext(config=cfg, vehicle=vehicle, wifi=wifi, tracking=tracking)
    return SimpleNamespace(client=TestClient(create_app(ctx)), vehicle=vehicle, fc=fc, wifi=wifi,
                           tracking=tracking, cfg=cfg)


@pytest.fixture
def api(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> SimpleNamespace:
    return build(*fc_vehicle)


def assert_error(resp: Any, code: int, error: Optional[str] = None, message: Optional[str] = None) -> dict:
    assert resp.status_code == code, resp.text
    body = resp.json()
    assert body["success"] is False and body["code"] == code and TS.match(body["timestamp"])
    assert isinstance(body["message"], str) and body["message"]
    if error:
        assert body["error"] == error
    if message:
        assert body["message"] == message
    return body


def command(api: SimpleNamespace, name: str, **params: Any) -> Any:
    return api.client.post("/api/command", json={"command": name, "params": params})


# --------------------------------------------------------------------------- health / telemetry
def test_health(api: SimpleNamespace) -> None:
    r = api.client.get("/api/health")
    assert r.status_code == 200
    body = r.json()
    assert body["success"] is True and body["status"] == "running" and body["version"] == "1.0.0"
    assert TS.match(body["timestamp"])
    assert body["mavlink"]["connected"] is False
    api.fc.send_heartbeat()
    assert api.client.get("/api/health").json()["mavlink"]["connected"] is True


def test_telemetry_defaults_before_gps(api: SimpleNamespace) -> None:
    body = api.client.get("/api/telemetry").json()
    assert body["success"] is True
    d = body["data"]
    for key in ("lat", "lon", "alt", "fix", "sats", "hdop", "speed", "heading", "timestamp"):
        assert key in d
    assert d["fix"] == "No Fix" and d["sats"] == 0 and d["hdop"] == 99.99 and d["connected"] is False
    assert isinstance(d["lat"], float) and isinstance(d["speed"], float)


def test_telemetry_from_mavlink(api: SimpleNamespace) -> None:
    api.fc.set_state(armed=True, mode="LOITER")
    api.fc.send_telemetry(lat=37.7749, lon=-122.4194, alt=120.5, sats=12, eph=120, groundspeed=3.25, heading=270,
                          battery=85)
    d = api.client.get("/api/telemetry").json()["data"]
    assert d["lat"] == pytest.approx(37.7749) and d["lon"] == pytest.approx(-122.4194)
    assert d["alt"] == pytest.approx(120.5) and d["fix"] == "3D" and d["sats"] == 12
    assert d["hdop"] == pytest.approx(1.2) and d["speed"] == pytest.approx(3.25) and d["heading"] == 270
    assert d["armed"] is True and d["mode"] == "LOITER" and d["battery_remaining"] == 85
    assert d["relative_alt"] == pytest.approx(10.0) and d["connected"] is True
    assert TS.match(d["timestamp"])


# --------------------------------------------------------------------------- commands
def test_arm_motors_success(api: SimpleNamespace) -> None:
    api.fc.set_state(armed=False, mode="GUIDED")
    api.fc.send_telemetry()
    r = command(api, "arm_motors", force=False, checks=["battery", "gps", "compass"])
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["success"] is True and body["command"] == "arm_motors"
    assert body["message"] == "Motors armed successfully" and TS.match(body["timestamp"])
    assert body["result"]["battery_level"] == 85 and body["result"]["gps_fix"] == "3D"
    assert body["result"]["compass_calibrated"] is True
    assert api.vehicle.snapshot().armed
    assert api.fc.commands(mavlink.MAV_CMD_COMPONENT_ARM_DISARM)[-1].param2 == 0


def test_arm_force_and_precheck(api: SimpleNamespace) -> None:
    api.fc.send_heartbeat()
    api.fc.send_telemetry(fix_type=1)
    assert_error(command(api, "arm_motors", checks=["gps"]), 409, "precheck_failed")
    assert api.fc.commands(mavlink.MAV_CMD_COMPONENT_ARM_DISARM) == []  # never sent
    r = command(api, "arm_motors", force=True, checks=["gps"])  # force skips companion checks
    assert r.status_code == 200
    assert api.fc.commands(mavlink.MAV_CMD_COMPONENT_ARM_DISARM)[-1].param2 == 21196
    assert_error(command(api, "arm_motors", checks=["radar"]), 400, "invalid_request")


def test_command_rejected_and_timeout(api: SimpleNamespace) -> None:
    api.fc.send_heartbeat()
    api.fc.ack_results[mavlink.MAV_CMD_COMPONENT_ARM_DISARM] = mavlink.MAV_RESULT_FAILED
    api.fc.reject_text = "PreArm: Throttle below failsafe"
    body = assert_error(command(api, "arm_motors"), 409, "command_rejected")
    assert "PreArm: Throttle below failsafe" in body["message"]
    assert body["result"]["mav_result"] == "FAILED"
    api.fc.respond = False
    assert_error(command(api, "disarm"), 504, "command_timeout")


def test_set_mode_land_rtl(api: SimpleNamespace) -> None:
    api.fc.send_heartbeat()
    r = command(api, "set_mode", mode="guided")
    assert r.status_code == 200 and r.json()["result"]["mode"] == "GUIDED"
    assert api.vehicle.snapshot().mode == "GUIDED"
    assert command(api, "land").status_code == 200 and api.vehicle.snapshot().mode == "LAND"
    assert command(api, "rtl").status_code == 200 and api.vehicle.snapshot().mode == "RTL"
    body = assert_error(command(api, "set_mode", mode="hyperspace"), 400, "invalid_request")
    assert "Unknown mode" in body["message"]
    assert_error(command(api, "set_mode"), 400, "invalid_request", "Missing required parameter: mode")


def test_takeoff_validation_and_success(api: SimpleNamespace) -> None:
    api.fc.set_state(armed=False, mode="STABILIZE")
    assert_error(command(api, "takeoff"), 400, "invalid_request", "Missing required parameter: alt")
    assert_error(command(api, "takeoff", alt=500), 400, "invalid_request")
    assert_error(command(api, "takeoff", alt="high"), 400, "invalid_request")
    assert_error(command(api, "takeoff", alt=10), 409, "precondition_failed")  # not armed/GUIDED
    assert api.fc.commands(mavlink.MAV_CMD_NAV_TAKEOFF) == []
    api.fc.set_state(armed=True, mode="GUIDED")
    r = command(api, "takeoff", alt=10)
    assert r.status_code == 200, r.text
    assert api.fc.commands(mavlink.MAV_CMD_NAV_TAKEOFF)[-1].param7 == 10


def test_reboot_only_when_disarmed(api: SimpleNamespace) -> None:
    api.fc.set_state(armed=True, mode="LOITER")
    assert_error(command(api, "reboot_fc"), 409, "precondition_failed")
    api.fc.set_state(armed=False, mode="LOITER")
    assert command(api, "reboot_fc").status_code == 200
    assert api.fc.commands(mavlink.MAV_CMD_PREFLIGHT_REBOOT_SHUTDOWN)[-1].param1 == 1


def test_command_errors(api: SimpleNamespace) -> None:
    assert_error(command(api, "arm_motors"), 503, "vehicle_not_connected")  # no heartbeat yet
    assert_error(command(api, "self_destruct"), 400, "unknown_command")
    assert_error(api.client.post("/api/command", json={"params": {}}), 400, "invalid_request",
                 "Missing required parameter: command")
    assert_error(api.client.post("/api/command", content=b"{not json"), 400, "invalid_request")
    assert_error(api.client.post("/api/command"), 400, "invalid_request")
    assert_error(api.client.post("/api/command", json=[1, 2]), 400, "invalid_request")


# --------------------------------------------------------------------------- WiFi
def test_wifi_missing_ssid_matches_spec(api: SimpleNamespace) -> None:
    assert_error(api.client.post("/api/wifi", json={"password": "secret123"}), 400, "invalid_request",
                 "Missing required parameter: ssid")


def test_wifi_accepts_credentials_in_dry_run(api: SimpleNamespace) -> None:
    r = api.client.post("/api/wifi", json={"ssid": "YourHomeNetwork", "password": "YourPassword",
                                           "security": "WPA2", "country": "US"})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["success"] is True and body["ssid"] == "YourHomeNetwork"
    assert body["estimated_restart_time"] == 30 and body["dry_run"] is True and body["message"]
    api.wifi.wait_idle()
    result = api.wifi.last_result
    assert result is not None and result.ok and result.dry_run
    joined = " ".join(result.commands)
    assert "YourPassword" not in joined and "********" in joined and "iw reg set US" in joined
    status = api.client.get("/api/wifi").json()
    assert status["success"] is True and status["dry_run"] is True


def test_wifi_validation(api: SimpleNamespace) -> None:
    assert_error(api.client.post("/api/wifi", json={"ssid": "Net", "password": "short", "security": "WPA2"}), 400)
    assert_error(api.client.post("/api/wifi", json={"ssid": "Net", "password": "x" * 10, "security": "WEP"}), 400)
    assert_error(api.client.post("/api/wifi", json={"ssid": "N" * 33, "password": "password1"}), 400)
    assert_error(api.client.post("/api/wifi", json={"ssid": "Net", "password": "password1", "country": "USA"}), 400)
    r = api.client.post("/api/wifi", json={"ssid": "Cafe", "security": "OPEN"})
    assert r.status_code == 200


# --------------------------------------------------------------------------- tracking
def test_tracking_start_status_stop(api: SimpleNamespace) -> None:
    r = api.client.post("/api/tracking/start", json={"mode": "follow", "distance": 6.0, "height": 3.0})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["success"] is True and body["status"] == "tracking_started"
    assert body["mode"] == "follow" and body["target_distance"] == 6.0 and TS.match(body["timestamp"])
    assert body["control_state"] == "standby"  # vehicle not armed/GUIDED -> no movement

    st = api.client.get("/api/tracking/status").json()
    assert st["success"] is True and st["status"] == "tracking_active" and st["mode"] == "follow"
    for key, typ in (("target_detected", bool), ("target_distance", float), ("confidence", float),
                     ("tracking_duration", float)):
        assert isinstance(st[key], typ), key

    r = api.client.post("/api/tracking/stop")
    assert r.status_code == 200
    assert r.json()["status"] == "tracking_stopped" and r.json()["reason"] == "user_requested"
    assert api.client.get("/api/tracking/status").json()["status"] == "idle"


def test_tracking_start_defaults_and_validation(api: SimpleNamespace) -> None:
    r = api.client.post("/api/tracking/start")  # body is optional
    assert r.status_code == 200 and r.json()["target_distance"] == 5.0
    assert_error(api.client.post("/api/tracking/start", json={"distance": 0.5}), 400, "invalid_request")
    assert_error(api.client.post("/api/tracking/start", json={"height": 100}), 400, "invalid_request")
    assert_error(api.client.post("/api/tracking/start", json={"mode": "orbit"}), 400, "invalid_request")


def test_tracking_unavailable_without_camera(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    api = build(*fc_vehicle, camera=False)
    assert_error(api.client.post("/api/tracking/start"), 503, "tracking_unavailable")
    assert api.client.get("/api/tracking/status").json()["status"] == "idle"


# --------------------------------------------------------------------------- HTTP plumbing
def test_404_405_and_cors(api: SimpleNamespace) -> None:
    assert_error(api.client.get("/api/nope"), 404, "not_found")
    assert_error(api.client.get("/api/command"), 405, "method_not_allowed")
    r = api.client.get("/api/health", headers={"Origin": "http://phone.local"})
    assert r.headers.get("access-control-allow-origin") == "*"
    r = api.client.options("/api/command", headers={
        "Origin": "http://phone.local", "Access-Control-Request-Method": "POST",
        "Access-Control-Request-Headers": "content-type"})
    assert r.status_code == 200 and r.headers.get("access-control-allow-origin") == "*"


def test_rate_limit(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    api = build(*fc_vehicle, rate_limit_per_minute=3)
    for _ in range(3):
        assert api.client.get("/api/telemetry").status_code == 200
    assert_error(api.client.get("/api/telemetry"), 429, "rate_limited")


def test_optional_api_key(fc_vehicle: tuple[Vehicle, FakeAutopilot]) -> None:
    api = build(*fc_vehicle, api_key="s3cret")
    assert api.client.get("/api/health").status_code == 200  # health stays open
    assert_error(api.client.get("/api/telemetry"), 401, "unauthorized")
    assert api.client.get("/api/telemetry", headers={"X-API-Key": "s3cret"}).status_code == 200
    assert api.client.get("/api/telemetry", headers={"Authorization": "Bearer s3cret"}).status_code == 200
