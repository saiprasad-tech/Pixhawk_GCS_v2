"""WiFi provisioning through NetworkManager (``nmcli``), used by POST /api/wifi and BLE.

Raspberry Pi OS Bookworm uses NetworkManager. On non-Linux hosts or when ``nmcli`` is missing the
manager runs in *dry-run* mode: it validates input and logs the exact commands (password masked)
without touching the network, so the API is testable on Windows/macOS.
"""

from __future__ import annotations

import logging
import platform
import re
import shutil
import subprocess
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, Optional, Sequence, Union

from .config import WifiConfig

log = logging.getLogger(__name__)

#: API "security" value -> nmcli wifi-sec.key-mgmt (None = open network)
SECURITY_MAP: dict[str, Optional[str]] = {
    "WPA2": "wpa-psk",
    "WPA": "wpa-psk",
    "WPA-PSK": "wpa-psk",
    "WPA2-PSK": "wpa-psk",
    "WPA/WPA2": "wpa-psk",
    "WPA2/WPA3": "wpa-psk",
    "WPA3": "sae",
    "SAE": "sae",
    "OPEN": None,
    "NONE": None,
}
_HEX64 = re.compile(r"^[0-9a-fA-F]{64}$")
_COUNTRY = re.compile(r"^[A-Za-z]{2}$")
MASK = "********"

Runner = Callable[[Sequence[str], float], "tuple[int, str]"]


class WifiValidationError(ValueError):
    pass


@dataclass
class WifiRequest:
    ssid: str
    password: str = ""
    key_mgmt: Optional[str] = "wpa-psk"
    country: Optional[str] = None
    hidden: bool = False


@dataclass
class WifiResult:
    ok: bool
    dry_run: bool
    ssid: str
    message: str
    commands: list[str] = field(default_factory=list)  # password masked
    finished_at: float = field(default_factory=time.time)

    def as_dict(self) -> dict[str, object]:
        return {
            "ok": self.ok,
            "dry_run": self.dry_run,
            "ssid": self.ssid,
            "message": self.message,
            "commands": self.commands,
            "finished_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(self.finished_at)),
        }


def _default_runner(cmd: Sequence[str], timeout: float) -> tuple[int, str]:
    try:
        proc = subprocess.run(list(cmd), capture_output=True, text=True, timeout=timeout, check=False)
        return proc.returncode, (proc.stdout + proc.stderr).strip()
    except (OSError, subprocess.TimeoutExpired) as exc:
        return 1, str(exc)


def mask_command(cmd: Sequence[str]) -> str:
    out: list[str] = []
    hide_next = False
    for arg in cmd:
        out.append(MASK if hide_next else arg)
        hide_next = arg in ("wifi-sec.psk", "802-11-wireless-security.psk", "password")
    return " ".join(f"'{a}'" if (" " in a or not a) else a for a in out)


def detect_dry_run(setting: Union[str, bool]) -> tuple[bool, str]:
    """Decide dry-run mode from the config value (``auto`` | true | false)."""
    if setting is True or str(setting).lower() in ("true", "yes", "1"):
        return True, "configured"
    if setting is False or str(setting).lower() in ("false", "no", "0"):
        return False, "configured"
    if platform.system() != "Linux":
        return True, f"not running on Linux ({platform.system()})"
    if shutil.which("nmcli") is None:
        return True, "nmcli not found"
    return False, "nmcli available"


class WifiManager:
    def __init__(
        self,
        cfg: WifiConfig,
        runner: Optional[Runner] = None,
        dry_run: Optional[bool] = None,
    ) -> None:
        self.cfg = cfg
        if dry_run is None:
            self.dry_run, self.dry_run_reason = detect_dry_run(cfg.dry_run)
        else:
            self.dry_run, self.dry_run_reason = dry_run, "forced"
        self._runner: Runner = runner or _default_runner
        self._lock = threading.Lock()
        self._timer: Optional[threading.Timer] = None
        self.applying = False
        self.last_result: Optional[WifiResult] = None
        if self.dry_run:
            log.info("WiFi provisioning in DRY-RUN mode (%s): nmcli commands are logged, not executed",
                     self.dry_run_reason)

    # ------------------------------------------------------------------ validation
    @staticmethod
    def validate(
        ssid: object,
        password: object = "",
        security: Optional[str] = None,
        country: Optional[str] = None,
        hidden: bool = False,
    ) -> WifiRequest:
        if not isinstance(ssid, str) or not ssid.strip():
            raise WifiValidationError("Missing required parameter: ssid")
        if len(ssid.encode("utf-8")) > 32:
            raise WifiValidationError("ssid must be at most 32 bytes")
        if any(ord(c) < 32 for c in ssid):
            raise WifiValidationError("ssid contains control characters")
        if password is None:
            password = ""
        if not isinstance(password, str):
            raise WifiValidationError("password must be a string")
        if any(ord(c) < 32 for c in password):
            raise WifiValidationError("password contains control characters")

        if security is None or not str(security).strip():
            key_mgmt: Optional[str] = "wpa-psk" if password else None
        else:
            sec = str(security).strip().upper()
            if sec == "WEP":
                raise WifiValidationError("WEP networks are not supported")
            if sec not in SECURITY_MAP:
                raise WifiValidationError(
                    f"Unsupported security '{security}'. Use one of: WPA2, WPA, WPA3, OPEN"
                )
            key_mgmt = SECURITY_MAP[sec]

        if key_mgmt is None:
            if password:
                raise WifiValidationError("password given for an open network (security OPEN)")
        elif key_mgmt == "wpa-psk":
            if not (8 <= len(password) <= 63 or _HEX64.match(password)):
                raise WifiValidationError("WPA/WPA2 password must be 8-63 characters (or 64 hex digits)")
        elif not 8 <= len(password) <= 63:
            raise WifiValidationError("WPA3 password must be 8-63 characters")

        cc: Optional[str] = None
        if country:
            if not isinstance(country, str) or not _COUNTRY.match(country):
                raise WifiValidationError("country must be a 2-letter ISO 3166 code, e.g. US")
            cc = country.upper()
        return WifiRequest(ssid=ssid, password=password, key_mgmt=key_mgmt, country=cc, hidden=bool(hidden))

    # ------------------------------------------------------------------ commands
    def connection_name(self, ssid: str) -> str:
        return f"{self.cfg.connection_prefix}{ssid}"

    def build_commands(self, req: WifiRequest) -> list[tuple[list[str], bool]]:
        """Return ``(command, must_succeed)`` pairs in execution order."""
        name = self.connection_name(req.ssid)
        cmds: list[tuple[list[str], bool]] = []
        if req.country:
            cmds.append((["iw", "reg", "set", req.country], False))
        cmds.append((["nmcli", "connection", "delete", "id", name], False))  # replace a stale profile
        add = [
            "nmcli", "connection", "add", "type", "wifi", "ifname", self.cfg.interface,
            "con-name", name, "ssid", req.ssid,
            "connection.autoconnect", "yes", "connection.autoconnect-priority", "10",
        ]
        if req.hidden:
            add += ["802-11-wireless.hidden", "yes"]
        if req.key_mgmt:
            add += ["wifi-sec.key-mgmt", req.key_mgmt, "wifi-sec.psk", req.password]
        cmds.append((add, True))
        cmds.append((["nmcli", "--wait", str(self.cfg.connect_timeout_s), "connection", "up", "id", name], True))
        return cmds

    def apply(self, req: WifiRequest) -> WifiResult:
        """Run the nmcli sequence synchronously (or log it in dry-run mode)."""
        with self._lock:
            self.applying = True
        try:
            result = self._apply(req)
        finally:
            with self._lock:
                self.applying = False
        self.last_result = result
        return result

    def _apply(self, req: WifiRequest) -> WifiResult:
        commands = self.build_commands(req)
        masked = [mask_command(c) for c, _ in commands]
        if self.dry_run:
            for line in masked:
                log.info("[wifi dry-run] %s", line)
            return WifiResult(True, True, req.ssid, "dry run: commands logged, network unchanged", masked)
        for (cmd, must_succeed), line in zip(commands, masked):
            log.info("[wifi] %s", line)
            code, output = self._runner(cmd, float(self.cfg.connect_timeout_s + 15))
            if code == 0:
                continue
            if not must_succeed:
                log.info("[wifi] (ignored) %s -> %s", cmd[0:3], output)
                continue
            log.error("[wifi] failed (%d): %s", code, output)
            message = f"failed to connect to '{req.ssid}': {output or f'exit code {code}'}"
            if self.cfg.fallback_to_hotspot and self.cfg.hotspot_connection:
                fb = ["nmcli", "connection", "up", "id", self.cfg.hotspot_connection]
                masked.append(mask_command(fb))
                fb_code, fb_out = self._runner(fb, 30.0)
                message += "; hotspot re-enabled" if fb_code == 0 else f"; hotspot fallback failed: {fb_out}"
            return WifiResult(False, False, req.ssid, message, masked)
        return WifiResult(True, False, req.ssid, f"connected to '{req.ssid}'", masked)

    def schedule_apply(self, req: WifiRequest, delay: Optional[float] = None) -> None:
        """Apply in the background after ``delay`` so the HTTP/BLE reply goes out first."""
        delay = self.cfg.apply_delay_s if delay is None else delay
        with self._lock:
            if self._timer is not None:
                self._timer.cancel()
            self._timer = threading.Timer(delay, self._run_scheduled, args=(req,))
            self._timer.daemon = True
            self._timer.start()

    def _run_scheduled(self, req: WifiRequest) -> None:
        try:
            result = self.apply(req)
            (log.info if result.ok else log.error)("WiFi provisioning: %s", result.message)
        except Exception:  # noqa: BLE001
            log.exception("WiFi provisioning failed")

    def wait_idle(self, timeout: float = 5.0) -> None:
        """Wait for a scheduled apply to finish (used by tests)."""
        timer = self._timer
        if timer is not None:
            timer.join(timeout)

    # ------------------------------------------------------------------ status
    def active_connections(self) -> list[dict[str, str]]:
        if self.dry_run:
            return []
        code, out = self._runner(["nmcli", "-t", "-f", "NAME,TYPE,DEVICE", "connection", "show", "--active"], 5.0)
        if code != 0:
            return []
        conns = []
        for line in out.splitlines():
            parts = re.split(r"(?<!\\):", line)
            if len(parts) >= 3:
                conns.append({"name": parts[0].replace("\\:", ":"), "type": parts[1], "device": parts[2]})
        return conns

    def status(self) -> dict[str, object]:
        conns = self.active_connections()
        mode = "unknown"
        for c in conns:
            if c["device"] == self.cfg.interface:
                mode = "hotspot" if c["name"] == self.cfg.hotspot_connection else "client"
        return {
            "dry_run": self.dry_run,
            "dry_run_reason": self.dry_run_reason,
            "interface": self.cfg.interface,
            "mode": mode,
            "active_connections": conns,
            "applying": self.applying,
            "last_result": self.last_result.as_dict() if self.last_result else None,
        }
