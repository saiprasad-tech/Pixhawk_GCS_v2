"""Configuration: typed dataclasses with defaults, loaded/merged from a YAML file.

Unknown keys are rejected so a typo in a gain or limit fails loudly instead of being ignored.
"""

from __future__ import annotations

import dataclasses
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Union

#: The ``companion/`` project directory (parent of this package). Relative model paths resolve here.
PROJECT_ROOT = Path(__file__).resolve().parent.parent


class ConfigError(ValueError):
    """Raised for invalid configuration files or values."""


@dataclass
class MavlinkConfig:
    device: str = "/dev/serial0"  # Pi UART (GPIO14/15). Use /dev/ttyACM0 for Pixhawk USB.
    baud: int = 921600
    sim_connection: str = "udpin:0.0.0.0:14551"  # used by --sim when no connection string is given
    udp_server_host: str = "0.0.0.0"
    udp_server_port: int = 14550  # 0 disables. GCS apps that send here get replies at their address.
    udp_peer_timeout: float = 15.0  # forget a UDP peer after this many seconds of silence
    udp_outputs: list[str] = field(default_factory=list)  # fixed "host:port" outputs (unicast or broadcast)
    tcp_server_host: str = "0.0.0.0"
    tcp_server_port: int = 5760  # 0 disables
    tcp_max_clients: int = 8
    source_system: int = 1
    source_component: int = 191  # MAV_COMP_ID_ONBOARD_COMPUTER
    target_system: int = 1  # 0 = adopt the sysid of the first autopilot heartbeat
    target_component: int = 1  # MAV_COMP_ID_AUTOPILOT1
    heartbeat_hz: float = 1.0
    heartbeat_timeout: float = 3.0  # FC considered disconnected after this long without a heartbeat
    command_timeout: float = 3.0  # COMMAND_ACK wait (seconds)
    request_streams: bool = True  # ask the FC for telemetry if it is not streaming any
    stream_rate_hz: int = 4
    companion_heartbeat_to_gcs: bool = True  # also send the companion HEARTBEAT to GCS endpoints


@dataclass
class ApiConfig:
    host: str = "0.0.0.0"
    port: int = 8000
    extra_ports: list[int] = field(default_factory=list)  # e.g. [80] so http://192.168.4.1/api/wifi works
    cors_origins: list[str] = field(default_factory=lambda: ["*"])
    api_key: str = ""  # if set, require "X-API-Key: <key>" (or "Authorization: Bearer <key>")
    rate_limit_per_minute: int = 1200  # per client IP; 0 disables
    max_takeoff_alt: float = 50.0
    min_takeoff_alt: float = 1.0
    min_arm_battery_percent: int = 20  # used when arm_motors asks for the "battery" check


@dataclass
class CameraConfig:
    enabled: bool = True
    backend: str = "auto"  # auto | picamera2 | opencv | test
    device_index: int = 0  # OpenCV VideoCapture index
    width: int = 640
    height: int = 480
    fps: int = 15
    jpeg_quality: int = 75
    rotate_180: bool = False
    overlay: bool = True  # draw tracking bbox on the stream
    vfov_deg: float = 48.8  # vertical field of view (Pi Camera v2: 48.8, v3: 41.0) for distance estimates
    host: str = "0.0.0.0"
    port: int = 8080


@dataclass
class TrackingConfig:
    detector: str = "auto"  # auto | mobilenet_ssd | hog | synthetic
    prototxt: str = "models/MobileNetSSD_deploy.prototxt"
    caffemodel: str = "models/MobileNetSSD_deploy.caffemodel"
    confidence_threshold: float = 0.5
    detect_max_hz: float = 10.0
    control_hz: float = 10.0
    default_distance_m: float = 5.0
    min_distance_m: float = 2.0
    max_distance_m: float = 30.0
    person_height_m: float = 1.7
    # Yaw: normalized horizontal offset in [-1, 1] -> deg/s
    yaw_gain_deg_s: float = 60.0
    yaw_deadband: float = 0.05
    max_yaw_rate_deg_s: float = 30.0
    # Forward: relative bbox-height error (target_h - h) / target_h -> m/s
    forward_gain: float = 2.0
    size_deadband: float = 0.1
    max_forward_speed: float = 2.0
    max_backward_speed: float = 1.0
    # Optional altitude hold when /api/tracking/start supplies "height"
    altitude_gain: float = 0.5
    altitude_deadband_m: float = 0.3
    max_climb_rate: float = 0.5
    min_follow_height_m: float = 2.0
    max_follow_height_m: float = 30.0
    # Safety
    min_engage_altitude_m: float = 1.5  # never send velocity commands below this relative altitude
    detection_timeout_s: float = 0.5  # detections older than this count as "no target"
    lost_timeout_s: float = 5.0  # target missing this long -> switch to lost_mode and stop
    lost_mode: str = "LOITER"


@dataclass
class WifiConfig:
    interface: str = "wlan0"
    dry_run: Union[str, bool] = "auto"  # auto: dry-run when not on Linux or nmcli is missing
    hotspot_connection: str = "pixhawk-hotspot"  # NetworkManager connection created by scripts/softap_mode.sh
    fallback_to_hotspot: bool = True  # re-enable the hotspot if joining the new network fails
    connection_prefix: str = "gcs-"
    apply_delay_s: float = 2.0  # let the HTTP response go out before the network restarts
    connect_timeout_s: int = 45
    estimated_restart_time: int = 30


@dataclass
class BleConfig:
    enabled: bool = True
    name: str = "PixhawkCompanion"
    service_uuid: str = "0000abcd-0000-1000-8000-00805f9b34fb"
    ssid_uuid: str = "0000abce-0000-1000-8000-00805f9b34fb"
    password_uuid: str = "0000abcf-0000-1000-8000-00805f9b34fb"
    command_uuid: str = "0000abd0-0000-1000-8000-00805f9b34fb"
    apply_on_password_write: bool = True  # password write schedules APPLY_WIFI after a short delay
    password_apply_delay_s: float = 2.0


@dataclass
class Config:
    mavlink: MavlinkConfig = field(default_factory=MavlinkConfig)
    api: ApiConfig = field(default_factory=ApiConfig)
    camera: CameraConfig = field(default_factory=CameraConfig)
    tracking: TrackingConfig = field(default_factory=TrackingConfig)
    wifi: WifiConfig = field(default_factory=WifiConfig)
    ble: BleConfig = field(default_factory=BleConfig)
    log_level: str = "INFO"


def resolve_path(path: str) -> Path:
    """Resolve a config path; relative paths are relative to the ``companion/`` project root."""
    p = Path(path).expanduser()
    return p if p.is_absolute() else PROJECT_ROOT / p


def _coerce(value: Any, default: Any, where: str) -> Any:
    if isinstance(default, bool):
        if not isinstance(value, bool):
            raise ConfigError(f"{where}: expected true/false, got {value!r}")
        return value
    if isinstance(default, float):
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ConfigError(f"{where}: expected a number, got {value!r}")
        return float(value)
    if isinstance(default, int):
        if isinstance(value, bool) or not isinstance(value, int):
            raise ConfigError(f"{where}: expected an integer, got {value!r}")
        return value
    if isinstance(default, list):
        if not isinstance(value, list):
            raise ConfigError(f"{where}: expected a list, got {value!r}")
        return list(value)
    if isinstance(default, str) and not isinstance(value, str):
        # dry_run is the only Union[str, bool] field; everything else must be a string
        if where.endswith("dry_run") and isinstance(value, bool):
            return value
        raise ConfigError(f"{where}: expected a string, got {value!r}")
    return value


def _merge(target: Any, data: dict[str, Any], prefix: str) -> None:
    if not isinstance(data, dict):
        raise ConfigError(f"{prefix or 'config'}: expected a mapping")
    fields = {f.name: f for f in dataclasses.fields(target)}
    for key, value in data.items():
        where = f"{prefix}.{key}" if prefix else key
        if key not in fields:
            raise ConfigError(f"unknown config key: {where}")
        current = getattr(target, key)
        if dataclasses.is_dataclass(current):
            _merge(current, value or {}, where)
        else:
            setattr(target, key, _coerce(value, current, where))


def config_from_dict(data: dict[str, Any] | None) -> Config:
    cfg = Config()
    if data:
        _merge(cfg, data, "")
    return cfg


def load_config(path: str | Path | None) -> Config:
    """Load a YAML config file (or return defaults when ``path`` is None)."""
    if path is None:
        return Config()
    import yaml

    p = Path(path)
    if not p.is_file():
        raise ConfigError(f"config file not found: {p}")
    try:
        data = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
    except yaml.YAMLError as exc:
        raise ConfigError(f"invalid YAML in {p}: {exc}") from exc
    return config_from_dict(data)
