"""Config loading, validation and CLI overrides."""

from __future__ import annotations

from pathlib import Path

import pytest

from companion.config import PROJECT_ROOT, ConfigError, config_from_dict, load_config
from companion.main import apply_overrides, build_endpoints, build_master, parse_args
from companion.mavlink_router import SerialLink, TcpClientLink, TcpServerEndpoint, UdpInLink, UdpServerEndpoint


def test_example_config_loads() -> None:
    cfg = load_config(PROJECT_ROOT / "config.example.yaml")
    assert cfg.mavlink.device == "/dev/serial0" and cfg.mavlink.baud == 921600
    assert cfg.api.port == 8000 and cfg.camera.port == 8080
    assert cfg.mavlink.source_component == 191
    assert cfg.tracking.max_forward_speed == 2.0 and cfg.tracking.max_yaw_rate_deg_s == 30.0


def test_unknown_keys_and_bad_types_are_rejected(tmp_path: Path) -> None:
    with pytest.raises(ConfigError, match="tracking.max_forwrd_speed"):
        config_from_dict({"tracking": {"max_forwrd_speed": 3}})
    with pytest.raises(ConfigError, match="expected a number"):
        config_from_dict({"tracking": {"max_forward_speed": "fast"}})
    with pytest.raises(ConfigError, match="true/false"):
        config_from_dict({"camera": {"enabled": "yes"}})
    cfg = config_from_dict({"tracking": {"max_forward_speed": 1}, "wifi": {"dry_run": True}})
    assert cfg.tracking.max_forward_speed == 1.0 and isinstance(cfg.tracking.max_forward_speed, float)
    assert cfg.wifi.dry_run is True
    bad = tmp_path / "bad.yaml"
    bad.write_text("mavlink: [unclosed", encoding="utf-8")
    with pytest.raises(ConfigError):
        load_config(bad)


def test_sim_flag_selects_simulator_link_and_forces_wifi_dry_run() -> None:
    args = parse_args(["--sim"])
    cfg = config_from_dict({})
    apply_overrides(cfg, args)
    master = build_master(cfg, args.sim)
    assert isinstance(master, UdpInLink) and master.port == 14551
    assert cfg.wifi.dry_run is True

    args = parse_args(["--sim", "tcp:127.0.0.1:5760", "--no-camera"])
    cfg = config_from_dict({})
    apply_overrides(cfg, args)
    master = build_master(cfg, args.sim)
    assert isinstance(master, TcpClientLink) and not cfg.camera.enabled
    # our TCP server would collide with SITL's own port 5760, so it is skipped
    assert not any(isinstance(e, TcpServerEndpoint) for e in build_endpoints(cfg.mavlink, master))


def test_serial_default_and_device_override() -> None:
    cfg = config_from_dict({})
    apply_overrides(cfg, parse_args(["--device", "/dev/ttyACM0", "--baud", "115200"]))
    master = build_master(cfg, None)
    assert isinstance(master, SerialLink) and master.device == "/dev/ttyACM0" and master.baud == 115200
    eps = build_endpoints(cfg.mavlink, master)
    assert any(isinstance(e, UdpServerEndpoint) for e in eps) and any(isinstance(e, TcpServerEndpoint) for e in eps)
    cfg2 = config_from_dict({"mavlink": {"udp_outputs": ["192.168.4.255:14550", "oops"]}})
    with pytest.raises(ConfigError):
        build_endpoints(cfg2.mavlink, master)
