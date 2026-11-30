"""WiFi provisioning: validation, nmcli command construction, dry-run and failure fallback."""

from __future__ import annotations

from typing import Sequence

import pytest

from companion.config import WifiConfig
from companion.wifi import WifiManager, WifiValidationError, detect_dry_run, mask_command


class FakeRunner:
    """Records commands; fails any command containing all of ``fail_on``."""

    def __init__(self, *fail_on: str) -> None:
        self.calls: list[list[str]] = []
        self.fail_on = fail_on

    def __call__(self, cmd: Sequence[str], timeout: float) -> tuple[int, str]:
        self.calls.append(list(cmd))
        if self.fail_on and all(token in cmd for token in self.fail_on):
            return 4, "Error: Connection activation failed: Secrets were required, but not provided."
        return 0, ""


def test_validation_rules() -> None:
    v = WifiManager.validate
    with pytest.raises(WifiValidationError, match="Missing required parameter: ssid"):
        v("", "password1")
    with pytest.raises(WifiValidationError, match="8-63"):
        v("Net", "short", "WPA2")
    with pytest.raises(WifiValidationError, match="WEP"):
        v("Net", "abcdefgh", "WEP")
    with pytest.raises(WifiValidationError, match="open network"):
        v("Net", "abcdefgh", "OPEN")
    with pytest.raises(WifiValidationError, match="Unsupported security"):
        v("Net", "abcdefgh", "ENTERPRISE")
    with pytest.raises(WifiValidationError, match="32 bytes"):
        v("é" * 17, "abcdefgh")
    assert v("Net", "0123456789abcdef" * 4, "WPA2").key_mgmt == "wpa-psk"  # 64-hex raw PSK
    assert v("Net", "abcdefgh", "wpa3").key_mgmt == "sae"
    assert v("Net", "").key_mgmt is None  # no security given + no password -> open
    assert v("Net", "abcdefgh").key_mgmt == "wpa-psk"  # no security given + password -> WPA2
    assert v("Net", "abcdefgh", country="gb").country == "GB"


def test_build_commands_wpa2_hidden_with_country() -> None:
    mgr = WifiManager(WifiConfig(), dry_run=True)
    req = WifiManager.validate("My Net", "pass word!", "WPA2", "US", hidden=True)
    cmds = [c for c, _ in mgr.build_commands(req)]
    assert cmds[0] == ["iw", "reg", "set", "US"]
    assert cmds[1] == ["nmcli", "connection", "delete", "id", "gcs-My Net"]
    add = cmds[2]
    assert add[:6] == ["nmcli", "connection", "add", "type", "wifi", "ifname"]
    assert add[add.index("ssid") + 1] == "My Net"
    assert add[add.index("wifi-sec.key-mgmt") + 1] == "wpa-psk"
    assert add[add.index("wifi-sec.psk") + 1] == "pass word!"
    assert "802-11-wireless.hidden" in add
    assert cmds[3][-4:] == ["connection", "up", "id", "gcs-My Net"]


def test_open_network_has_no_security() -> None:
    mgr = WifiManager(WifiConfig(), dry_run=True)
    add = [c for c, _ in mgr.build_commands(WifiManager.validate("Cafe", "", "OPEN"))][1]
    assert "wifi-sec.key-mgmt" not in add


def test_dry_run_logs_masked_and_runs_nothing() -> None:
    runner = FakeRunner()
    mgr = WifiManager(WifiConfig(), runner=runner, dry_run=True)
    res = mgr.apply(WifiManager.validate("Home", "supersecret", "WPA2"))
    assert res.ok and res.dry_run and runner.calls == []
    assert all("supersecret" not in c for c in res.commands)
    assert any("********" in c for c in res.commands)


def test_real_mode_success_sequence() -> None:
    runner = FakeRunner()
    mgr = WifiManager(WifiConfig(), runner=runner, dry_run=False)
    res = mgr.apply(WifiManager.validate("Home", "supersecret", "WPA2"))
    assert res.ok and not res.dry_run
    assert [c[1:3] for c in runner.calls] == [["connection", "delete"], ["connection", "add"], ["--wait", "45"]]


def test_failed_connect_falls_back_to_hotspot() -> None:
    runner = FakeRunner("up", "gcs-Home")  # joining the new network fails (wrong password)
    mgr = WifiManager(WifiConfig(), runner=runner, dry_run=False)
    res = mgr.apply(WifiManager.validate("Home", "wrongpass", "WPA2"))
    assert not res.ok and "hotspot re-enabled" in res.message
    assert runner.calls[-1] == ["nmcli", "connection", "up", "id", "pixhawk-hotspot"]


def test_schedule_apply_runs_in_background() -> None:
    mgr = WifiManager(WifiConfig(apply_delay_s=0.01), dry_run=True)
    mgr.schedule_apply(WifiManager.validate("Home", "supersecret"))
    mgr.wait_idle()
    assert mgr.last_result is not None and mgr.last_result.ok


def test_mask_and_dry_run_detection() -> None:
    assert "hunter22" not in mask_command(["nmcli", "x", "wifi-sec.psk", "hunter22"])
    assert detect_dry_run(True)[0] is True
    assert detect_dry_run(False)[0] is False
    import platform
    import shutil

    auto = detect_dry_run("auto")[0]
    assert auto == (platform.system() != "Linux" or shutil.which("nmcli") is None)
