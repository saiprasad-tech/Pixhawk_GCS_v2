"""BLE GATT provisioning logic (transport-independent; no Bluetooth hardware needed)."""

from __future__ import annotations

import asyncio
from typing import Callable, Optional

import pytest

from companion.ble import BleProvisioningLogic, BleProvisioningServer
from companion.config import BleConfig
from companion.wifi import WifiRequest

CFG = BleConfig()


class FakeWifi:
    def __init__(self) -> None:
        self.applied: list[WifiRequest] = []

    def schedule_apply(self, req: WifiRequest, delay: Optional[float] = None) -> None:
        self.applied.append(req)


class FakeTimer:
    instances: list["FakeTimer"] = []

    def __init__(self, delay: float, fn: Callable[[], None]) -> None:
        self.delay, self.fn, self.cancelled, self.started, self.daemon = delay, fn, False, False, False
        FakeTimer.instances.append(self)

    def start(self) -> None:
        self.started = True

    def cancel(self) -> None:
        self.cancelled = True

    def fire(self) -> None:
        if not self.cancelled:
            self.fn()


@pytest.fixture
def setup():
    FakeTimer.instances.clear()
    wifi = FakeWifi()
    calls: list[str] = []
    logic = BleProvisioningLogic(
        CFG, wifi, start_tracking=lambda: calls.append("start"), stop_tracking=lambda: calls.append("stop"),
        timer_factory=FakeTimer,  # type: ignore[arg-type]
    )
    notified: list[str] = []
    logic.on_status_change = notified.append
    return logic, wifi, calls, notified


def test_ssid_password_then_apply_wifi(setup) -> None:
    logic, wifi, _, notified = setup
    logic.handle_write(CFG.ssid_uuid, b"Home Net")
    logic.handle_write(CFG.password_uuid.upper(), b"correct horse\x00")
    logic.handle_write(CFG.command_uuid, b"APPLY_WIFI")
    assert len(wifi.applied) == 1
    assert wifi.applied[0].ssid == "Home Net" and wifi.applied[0].password == "correct horse"
    assert logic.status == "WIFI_APPLYING Home Net" and notified[-1] == logic.status
    # the debounced password-triggered apply was cancelled, so nothing is applied twice
    for t in FakeTimer.instances:
        t.fire()
    logic.handle_write(CFG.command_uuid, b"APPLY_WIFI")
    assert len(wifi.applied) == 1


def test_password_write_alone_triggers_apply_after_delay(setup) -> None:
    logic, wifi, _, _ = setup
    logic.handle_write(CFG.ssid_uuid, b"Home")
    logic.handle_write(CFG.password_uuid, b"supersecret")
    assert wifi.applied == []
    timer = FakeTimer.instances[-1]
    assert timer.started and timer.delay == CFG.password_apply_delay_s
    timer.fire()
    assert [r.ssid for r in wifi.applied] == ["Home"]


def test_invalid_credentials_report_error(setup) -> None:
    logic, wifi, _, _ = setup
    logic.handle_write(CFG.ssid_uuid, b"Home")
    logic.handle_write(CFG.password_uuid, b"short")
    logic.handle_write(CFG.command_uuid, b"APPLY_WIFI")
    assert wifi.applied == [] and logic.status.startswith("ERR")


def test_open_network_via_apply_command(setup) -> None:
    logic, wifi, _, _ = setup
    logic.handle_write(CFG.ssid_uuid, b"Cafe")
    logic.handle_write(CFG.command_uuid, b"apply_wifi\n")
    assert wifi.applied[0].key_mgmt is None


def test_tracking_commands_and_reads(setup) -> None:
    logic, _, calls, _ = setup
    logic.handle_write(CFG.command_uuid, b"TRACK_START")
    assert calls == ["start"] and logic.status == "OK TRACK_START"
    logic.handle_write(CFG.command_uuid, b" track_stop ")
    assert calls == ["start", "stop"]
    logic.handle_write(CFG.command_uuid, b"LAUNCH")
    assert logic.status.startswith("ERR UNKNOWN_COMMAND")
    logic.handle_write(CFG.ssid_uuid, b"Home")
    logic.handle_write(CFG.password_uuid, b"supersecret")
    assert logic.handle_read(CFG.ssid_uuid) == b"Home"
    assert logic.handle_read(CFG.password_uuid) == b""  # write-only
    assert logic.handle_read(CFG.command_uuid) == logic.status.encode()


def test_tracking_error_is_reported(setup) -> None:
    logic, wifi, _, _ = setup

    def boom() -> None:
        raise RuntimeError("camera is disabled")

    logic._start_tracking = boom
    logic.handle_write(CFG.command_uuid, b"TRACK_START")
    assert logic.status == "ERR TRACK_START camera is disabled"


def test_server_disables_gracefully_without_bless(setup, monkeypatch) -> None:
    import builtins

    real_import = builtins.__import__

    def no_bless(name, *args, **kwargs):
        if name == "bless":
            raise ImportError("No module named 'bless'")
        return real_import(name, *args, **kwargs)

    monkeypatch.setattr(builtins, "__import__", no_bless)
    logic = setup[0]
    assert asyncio.run(BleProvisioningServer(CFG, logic).start()) is False
