"""HTTP API for the Android app (PI_API_SPEC.md), served on port 8000.

Every response carries ``success`` and ``timestamp``; errors use the spec format::

    {"success": false, "error": "invalid_request", "message": "...", "code": 400, "timestamp": "..."}

Request bodies are parsed manually (lenient about Content-Type, strict about content) so that
validation messages match the spec, e.g. ``Missing required parameter: ssid``.
"""

from __future__ import annotations

import json
import logging
import threading
import time
from collections import deque
from dataclasses import dataclass, field
from typing import Any, Callable, Optional, TypeVar

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, ValidationError
from starlette.concurrency import run_in_threadpool
from starlette.exceptions import HTTPException as StarletteHTTPException

from . import __version__
from .config import Config
from .tracking import TrackingManager, TrackingUnavailable
from .util import system_stats, utc_timestamp
from .vehicle import COPTER_MODES, CommandResult, Vehicle, VehicleState, normalize_mode_name
from .wifi import WifiManager, WifiValidationError

log = logging.getLogger(__name__)

ERROR_NAMES: dict[int, str] = {
    400: "invalid_request",
    401: "unauthorized",
    404: "not_found",
    405: "method_not_allowed",
    409: "conflict",
    429: "rate_limited",
    500: "internal_error",
    503: "service_unavailable",
    504: "timeout",
}
ARM_CHECKS = ("battery", "gps", "compass")


# --------------------------------------------------------------------------------------------------
# Errors
# --------------------------------------------------------------------------------------------------
class ApiError(Exception):
    def __init__(self, status_code: int, message: str, error: Optional[str] = None, **extra: Any) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.message = message
        self.error = error or ERROR_NAMES.get(status_code, "error")
        self.extra = extra


def error_response(status_code: int, message: str, error: Optional[str] = None, **extra: Any) -> JSONResponse:
    body: dict[str, Any] = {
        "success": False,
        "error": error or ERROR_NAMES.get(status_code, "error"),
        "message": message,
        "code": status_code,
        "timestamp": utc_timestamp(),
    }
    body.update(extra)
    return JSONResponse(body, status_code=status_code)


def _format_validation_error(errors: list[dict[str, Any]], prefix: str = "") -> str:
    if not errors:
        return "Invalid request"
    err = errors[0]
    loc = [str(p) for p in err.get("loc", ()) if p not in ("body", "query", "path")]
    name = prefix + (".".join(loc) or "body")
    if err.get("type") == "missing":
        return f"Missing required parameter: {name}"
    return f"Invalid parameter '{name}': {err.get('msg', 'invalid value')}"


# --------------------------------------------------------------------------------------------------
# Request models
# --------------------------------------------------------------------------------------------------
class _Model(BaseModel):
    model_config = ConfigDict(extra="ignore")


class WifiBody(_Model):
    ssid: str
    password: Optional[str] = ""
    security: Optional[str] = None
    country: Optional[str] = None
    hidden: bool = False


class TrackingStartBody(_Model):
    mode: str = "follow"
    distance: Optional[float] = None
    height: Optional[float] = None


class CommandBody(_Model):
    command: str
    params: Optional[dict[str, Any]] = None


class ArmParams(_Model):
    force: bool = False
    checks: list[str] = []


class DisarmParams(_Model):
    force: bool = False


class SetModeParams(_Model):
    mode: str


class TakeoffParams(_Model):
    alt: float


class NoParams(_Model):
    pass


M = TypeVar("M", bound=BaseModel)


def _validate(model: type[M], data: dict[str, Any], prefix: str = "") -> M:
    try:
        return model.model_validate(data)
    except ValidationError as exc:
        raise ApiError(400, _format_validation_error(exc.errors(), prefix)) from None


async def _read_json(request: Request, required: bool) -> dict[str, Any]:
    raw = await request.body()
    if not raw.strip():
        if required:
            raise ApiError(400, "Request body is required (JSON object)")
        return {}
    try:
        data = json.loads(raw)
    except (json.JSONDecodeError, UnicodeDecodeError):
        raise ApiError(400, "Request body must be valid JSON") from None
    if not isinstance(data, dict):
        raise ApiError(400, "Request body must be a JSON object")
    return data


# --------------------------------------------------------------------------------------------------
# Rate limiting
# --------------------------------------------------------------------------------------------------
class RateLimiter:
    """Sliding 60 s window per client key."""

    def __init__(self, per_minute: int) -> None:
        self.per_minute = per_minute
        self._hits: dict[str, deque[float]] = {}
        self._lock = threading.Lock()

    def allow(self, key: str) -> bool:
        if self.per_minute <= 0:
            return True
        now = time.monotonic()
        with self._lock:
            hits = self._hits.setdefault(key, deque())
            while hits and now - hits[0] > 60.0:
                hits.popleft()
            if len(hits) >= self.per_minute:
                return False
            hits.append(now)
            if len(self._hits) > 1024:  # forget idle clients
                for k in [k for k, v in self._hits.items() if not v or now - v[-1] > 60.0]:
                    del self._hits[k]
            return True


# --------------------------------------------------------------------------------------------------
# App
# --------------------------------------------------------------------------------------------------
@dataclass
class AppContext:
    config: Config
    vehicle: Vehicle
    wifi: WifiManager
    tracking: Optional[TrackingManager] = None
    router_status: Optional[Callable[[], dict[str, Any]]] = None
    camera_status: Optional[Callable[[], dict[str, Any]]] = None
    started: float = field(default_factory=time.monotonic)


def _ok(**fields: Any) -> dict[str, Any]:
    return {"success": True, **fields, "timestamp": utc_timestamp()}


def _r(value: Optional[float], digits: int, default: Optional[float] = None) -> Optional[float]:
    return default if value is None else round(value, digits)


def telemetry_data(v: VehicleState) -> dict[str, Any]:
    """Map vehicle state to the /api/telemetry ``data`` object (spec fields first, extras after)."""
    return {
        "lat": round(v.lat, 7),
        "lon": round(v.lon, 7),
        "alt": round(v.alt, 2),
        "fix": v.fix,
        "sats": v.satellites,
        "hdop": _r(v.hdop, 2, 99.99),  # 99.99 = unknown (GPS_RAW_INT.eph == UINT16_MAX)
        "speed": round(v.groundspeed, 2),
        "heading": round(v.heading, 1),
        "timestamp": utc_timestamp(),
        # ---- extras ----
        "relative_alt": _r(v.relative_alt, 2, 0.0),
        "climb": round(v.climb, 2),
        "vx": round(v.vx, 2),
        "vy": round(v.vy, 2),
        "vz": round(v.vz, 2),
        "armed": v.armed,
        "mode": v.mode,
        "battery_voltage": _r(v.battery_voltage, 2),
        "battery_current": _r(v.battery_current, 2),
        "battery_remaining": v.battery_remaining,
        "gps_fix_type": v.gps_fix_type,
        "connected": v.connected,
        "heartbeat_age": v.heartbeat_age,
        "position_age": v.position_age,
    }


def create_app(ctx: AppContext) -> FastAPI:
    cfg = ctx.config
    app = FastAPI(title="Pixhawk companion API", version=__version__)
    limiter = RateLimiter(cfg.api.rate_limit_per_minute)

    # ----- middleware (added inner -> outer; CORS outermost so errors carry CORS headers) -----
    @app.middleware("http")
    async def guard(request: Request, call_next: Callable[[Request], Any]) -> Any:
        if request.method != "OPTIONS":
            client = request.client.host if request.client else "unknown"
            if not limiter.allow(client):
                return error_response(429, "Too many requests; slow down")
            key = cfg.api.api_key
            if key and request.url.path != "/api/health":
                auth = request.headers.get("authorization", "")
                supplied = request.headers.get("x-api-key") or (auth[7:] if auth.lower().startswith("bearer ") else "")
                if supplied != key:
                    return error_response(401, "Missing or invalid API key")
        return await call_next(request)

    app.add_middleware(
        CORSMiddleware,
        allow_origins=cfg.api.cors_origins,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    # ----- error handlers -----
    @app.exception_handler(ApiError)
    async def _api_error(_request: Request, exc: ApiError) -> JSONResponse:
        return error_response(exc.status_code, exc.message, exc.error, **exc.extra)

    @app.exception_handler(StarletteHTTPException)
    async def _http_error(request: Request, exc: StarletteHTTPException) -> JSONResponse:
        messages = {404: f"Endpoint not found: {request.url.path}", 405: f"Method {request.method} not allowed"}
        resp = error_response(exc.status_code, messages.get(exc.status_code, str(exc.detail)))
        if exc.headers:
            resp.headers.update(exc.headers)
        return resp

    @app.exception_handler(RequestValidationError)
    async def _validation_error(_request: Request, exc: RequestValidationError) -> JSONResponse:
        return error_response(400, _format_validation_error(list(exc.errors())))

    @app.exception_handler(Exception)
    async def _unhandled(_request: Request, exc: Exception) -> JSONResponse:
        log.exception("unhandled API error")
        return error_response(500, f"Internal server error: {type(exc).__name__}")

    # ----- health / telemetry -----
    @app.get("/api/health")
    async def health() -> dict[str, Any]:
        v = ctx.vehicle.snapshot()
        return _ok(
            status="running",
            version=__version__,
            uptime=round(time.monotonic() - ctx.started, 1),
            mavlink={
                "connected": v.connected,
                "heartbeat_age": v.heartbeat_age,
                "mode": v.mode,
                "armed": v.armed,
                "router": ctx.router_status() if ctx.router_status else None,
            },
            camera=ctx.camera_status() if ctx.camera_status else {"backend": None, "error": "disabled"},
            tracking=ctx.tracking.status()["status"] if ctx.tracking else "unavailable",
            wifi_dry_run=ctx.wifi.dry_run,
            system=system_stats(),
        )

    @app.get("/api/telemetry")
    async def telemetry() -> dict[str, Any]:
        return _ok(data=telemetry_data(ctx.vehicle.snapshot()))

    # ----- tracking -----
    @app.post("/api/tracking/start")
    async def tracking_start(request: Request) -> dict[str, Any]:
        body = _validate(TrackingStartBody, await _read_json(request, required=False))
        if ctx.tracking is None:
            raise ApiError(503, "Person tracking is not available (camera disabled)", error="tracking_unavailable")
        try:
            result = await run_in_threadpool(
                ctx.tracking.start, body.mode.strip().lower(), body.distance, body.height
            )
        except ValueError as exc:
            raise ApiError(400, str(exc)) from None
        except TrackingUnavailable as exc:
            raise ApiError(503, str(exc), error="tracking_unavailable") from None
        return _ok(**result)

    @app.post("/api/tracking/stop")
    async def tracking_stop() -> dict[str, Any]:
        if ctx.tracking is None:
            return _ok(status="tracking_stopped", reason="user_requested")
        result = await run_in_threadpool(ctx.tracking.stop, "user_requested")
        return _ok(**result)

    @app.get("/api/tracking/status")
    async def tracking_status() -> dict[str, Any]:
        if ctx.tracking is None:
            return _ok(status="idle", mode="follow", target_detected=False, target_distance=0.0,
                       confidence=0.0, tracking_duration=0.0, available=False)
        return _ok(**ctx.tracking.status())

    # ----- WiFi -----
    @app.post("/api/wifi")
    async def wifi_configure(request: Request) -> dict[str, Any]:
        body = _validate(WifiBody, await _read_json(request, required=True))
        try:
            req = WifiManager.validate(body.ssid, body.password, body.security, body.country, body.hidden)
        except WifiValidationError as exc:
            raise ApiError(400, str(exc)) from None
        ctx.wifi.schedule_apply(req)
        message = (
            "WiFi credentials received (dry run: network unchanged)"
            if ctx.wifi.dry_run
            else "WiFi credentials received. Restarting network..."
        )
        return _ok(
            message=message,
            ssid=req.ssid,
            estimated_restart_time=cfg.wifi.estimated_restart_time,
            dry_run=ctx.wifi.dry_run,
        )

    @app.get("/api/wifi")
    async def wifi_status() -> dict[str, Any]:
        return _ok(**(await run_in_threadpool(ctx.wifi.status)))

    # ----- commands -----
    def raise_if_failed(res: CommandResult, command: str) -> None:
        if res.timed_out:
            raise ApiError(
                504,
                f"No COMMAND_ACK from the flight controller within {cfg.mavlink.command_timeout:g} s",
                error="command_timeout",
                command=command,
            )
        if not res.accepted:
            detail = f": {'; '.join(res.statustexts[-3:])}" if res.statustexts else ""
            raise ApiError(
                409,
                f"Flight controller rejected {command} ({res.result_name}){detail}",
                error="command_rejected",
                command=command,
                result={"mav_result": res.result_name, "statustext": res.statustexts},
            )

    def cmd_arm(p: ArmParams) -> tuple[str, dict[str, Any]]:
        snap = ctx.vehicle.snapshot()
        info = {"battery_level": snap.battery_remaining, "gps_fix": snap.fix, "compass_calibrated": snap.compass_healthy}
        if snap.armed:
            return "Motors already armed", {**info, "armed": True}
        if not p.force and p.checks:
            failures = []
            if "battery" in p.checks and (
                snap.battery_remaining is None or snap.battery_remaining < cfg.api.min_arm_battery_percent
            ):
                failures.append(f"battery {snap.battery_remaining}% (< {cfg.api.min_arm_battery_percent}%)"
                                if snap.battery_remaining is not None else "battery level unknown")
            if "gps" in p.checks and snap.fix != "3D":
                failures.append(f"GPS fix {snap.fix}")
            if "compass" in p.checks and snap.compass_healthy is not True:
                failures.append("compass unhealthy" if snap.compass_healthy is False else "compass health unknown")
            if failures:
                raise ApiError(409, "Pre-arm checks failed: " + ", ".join(failures), error="precheck_failed",
                               command="arm_motors", result=info)
        res = ctx.vehicle.arm(force=p.force)
        raise_if_failed(res, "arm_motors")
        return "Motors armed successfully", {**info, "armed": True, "forced": p.force, "mav_result": res.result_name}

    def cmd_disarm(p: DisarmParams) -> tuple[str, dict[str, Any]]:
        res = ctx.vehicle.disarm(force=p.force)
        raise_if_failed(res, "disarm")
        return "Motors disarmed", {"armed": False, "forced": p.force, "mav_result": res.result_name}

    def _mode(name: str, command: str) -> tuple[str, dict[str, Any]]:
        res = ctx.vehicle.set_mode(name)
        raise_if_failed(res, command)
        return f"Mode change to {name} accepted", {"mode": name, "mav_result": res.result_name}

    def cmd_set_mode(p: SetModeParams) -> tuple[str, dict[str, Any]]:
        canonical = normalize_mode_name(p.mode)
        if canonical is None:
            raise ApiError(400, f"Unknown mode '{p.mode}'. Valid ArduCopter modes: {', '.join(COPTER_MODES)}")
        return _mode(canonical, "set_mode")

    def cmd_takeoff(p: TakeoffParams) -> tuple[str, dict[str, Any]]:
        lo, hi = cfg.api.min_takeoff_alt, cfg.api.max_takeoff_alt
        if not lo <= p.alt <= hi:
            raise ApiError(400, f"Invalid parameter 'alt': must be between {lo:g} and {hi:g} m")
        snap = ctx.vehicle.snapshot()
        if not snap.armed or snap.mode != "GUIDED":
            raise ApiError(
                409,
                f"Takeoff requires the vehicle to be armed and in GUIDED mode "
                f"(currently {snap.mode}, {'armed' if snap.armed else 'disarmed'})",
                error="precondition_failed",
                command="takeoff",
            )
        res = ctx.vehicle.takeoff(p.alt)
        raise_if_failed(res, "takeoff")
        return f"Taking off to {p.alt:g} m", {"alt": p.alt, "mav_result": res.result_name}

    def cmd_land(_p: NoParams) -> tuple[str, dict[str, Any]]:
        return _mode("LAND", "land")

    def cmd_rtl(_p: NoParams) -> tuple[str, dict[str, Any]]:
        return _mode("RTL", "rtl")

    def cmd_reboot(_p: NoParams) -> tuple[str, dict[str, Any]]:
        if ctx.vehicle.snapshot().armed:
            raise ApiError(409, "Refusing to reboot the flight controller while armed",
                           error="precondition_failed", command="reboot_fc")
        res = ctx.vehicle.reboot_autopilot()
        raise_if_failed(res, "reboot_fc")
        return "Flight controller rebooting", {"mav_result": res.result_name}

    commands: dict[str, tuple[type[BaseModel], Callable[[Any], tuple[str, dict[str, Any]]]]] = {
        "arm_motors": (ArmParams, cmd_arm),
        "disarm": (DisarmParams, cmd_disarm),
        "set_mode": (SetModeParams, cmd_set_mode),
        "takeoff": (TakeoffParams, cmd_takeoff),
        "land": (NoParams, cmd_land),
        "rtl": (NoParams, cmd_rtl),
        "reboot_fc": (NoParams, cmd_reboot),
    }

    @app.post("/api/command")
    async def command(request: Request) -> dict[str, Any]:
        body = _validate(CommandBody, await _read_json(request, required=True))
        name = body.command.strip().lower()
        if name not in commands:
            raise ApiError(400, f"Unknown command: {body.command}. Supported: {', '.join(commands)}",
                           error="unknown_command")
        model, handler = commands[name]
        params = _validate(model, body.params or {}, prefix="")
        if isinstance(params, ArmParams):
            bad = [c for c in params.checks if c not in ARM_CHECKS]
            if bad:
                raise ApiError(400, f"Invalid parameter 'checks': unknown check(s) {bad}; allowed {list(ARM_CHECKS)}")
        if not ctx.vehicle.is_connected():
            raise ApiError(503, "Flight controller not connected (no heartbeat)", error="vehicle_not_connected",
                           command=name)
        log.info("API command: %s %s", name, body.params or {})
        message, result = await run_in_threadpool(handler, params)
        return _ok(message=message, command=name, result=result)

    return app
