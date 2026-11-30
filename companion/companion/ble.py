"""BLE GATT provisioning (optional; uses the ``bless`` library, imported lazily).

GATT layout (matches the Android app; see PI_API_SPEC.md "BLE provisioning"):

    service  0000abcd-0000-1000-8000-00805f9b34fb
      SSID     0000abce-...  read/write   UTF-8 SSID
      Password 0000abcf-...  write        UTF-8 password (never readable)
      Command  0000abd0-...  read/write/notify
               write: TRACK_START | TRACK_STOP | APPLY_WIFI
               read/notify: last status, e.g. "OK TRACK_START", "WIFI_APPLYING MyNet", "ERR ..."

Writing SSID + password schedules the WiFi change after ``password_apply_delay_s`` (if
``apply_on_password_write``); writing APPLY_WIFI applies immediately. Either way the credentials are
applied once, through the same :class:`~companion.wifi.WifiManager` as POST /api/wifi.
"""

from __future__ import annotations

import asyncio
import logging
import threading
from typing import Any, Callable, Optional

from .config import BleConfig
from .wifi import WifiManager, WifiValidationError

log = logging.getLogger(__name__)


def _decode(value: bytes) -> str:
    # Keep inner/leading spaces (valid in SSIDs and passphrases); drop NULs and line endings.
    return bytes(value).decode("utf-8", errors="replace").replace("\x00", "").rstrip("\r\n")


class BleProvisioningLogic:
    """Transport-independent GATT behaviour (unit-tested without BLE hardware)."""

    def __init__(
        self,
        cfg: BleConfig,
        wifi: WifiManager,
        start_tracking: Callable[[], object],
        stop_tracking: Callable[[], object],
        timer_factory: Callable[..., threading.Timer] = threading.Timer,
    ) -> None:
        self.cfg = cfg
        self.wifi = wifi
        self._start_tracking = start_tracking
        self._stop_tracking = stop_tracking
        self._timer_factory = timer_factory
        self._lock = threading.RLock()
        self._pending: Optional[threading.Timer] = None
        self._version = 0
        self._applied_version = -1
        self.ssid = ""
        self.password = ""
        self.status = "READY"
        self.on_status_change: Optional[Callable[[str], None]] = None

    def _set_status(self, status: str) -> None:
        self.status = status
        log.info("BLE status: %s", status)
        cb = self.on_status_change
        if cb is not None:
            try:
                cb(status)
            except Exception:  # noqa: BLE001
                log.exception("BLE status notify failed")

    # ------------------------------------------------------------------ GATT callbacks
    def handle_write(self, uuid: str, value: bytes) -> None:
        uuid = uuid.lower()
        with self._lock:
            if uuid == self.cfg.ssid_uuid.lower():
                self.ssid = _decode(value)
                self._version += 1
                self._set_status("SSID_SET")
                self._maybe_schedule()
            elif uuid == self.cfg.password_uuid.lower():
                self.password = _decode(value)
                self._version += 1
                self._set_status("PASSWORD_SET")
                self._maybe_schedule()
            elif uuid == self.cfg.command_uuid.lower():
                self.handle_command(_decode(value))
            else:
                log.warning("BLE write to unknown characteristic %s", uuid)

    def handle_read(self, uuid: str) -> bytes:
        uuid = uuid.lower()
        if uuid == self.cfg.ssid_uuid.lower():
            return self.ssid.encode("utf-8")
        if uuid == self.cfg.command_uuid.lower():
            return self.status.encode("utf-8")
        return b""  # the password is write-only

    def handle_command(self, text: str) -> None:
        cmd = text.strip().upper()
        if cmd == "TRACK_START":
            try:
                self._start_tracking()
                self._set_status("OK TRACK_START")
            except Exception as exc:  # noqa: BLE001 - report to the phone
                self._set_status(f"ERR TRACK_START {exc}")
        elif cmd == "TRACK_STOP":
            try:
                self._stop_tracking()
                self._set_status("OK TRACK_STOP")
            except Exception as exc:  # noqa: BLE001
                self._set_status(f"ERR TRACK_STOP {exc}")
        elif cmd == "APPLY_WIFI":
            self.apply_wifi()
        else:
            self._set_status(f"ERR UNKNOWN_COMMAND {cmd[:32]}")

    # ------------------------------------------------------------------ WiFi
    def _maybe_schedule(self) -> None:
        if not (self.cfg.apply_on_password_write and self.ssid and self.password):
            return
        if self._pending is not None:
            self._pending.cancel()
        self._pending = self._timer_factory(self.cfg.password_apply_delay_s, self.apply_wifi)
        self._pending.daemon = True
        self._pending.start()

    def apply_wifi(self) -> None:
        with self._lock:
            if self._pending is not None:
                self._pending.cancel()
                self._pending = None
            if self._applied_version == self._version:
                return  # these credentials were already applied
            try:
                req = WifiManager.validate(self.ssid, self.password)
            except WifiValidationError as exc:
                self._set_status(f"ERR {exc}")
                return
            self._applied_version = self._version
            self.wifi.schedule_apply(req, delay=0.5)
            self._set_status(f"WIFI_APPLYING {req.ssid}")


class BleProvisioningServer:
    """bless-based GATT server. ``start()`` returns False (and logs) if BLE is unavailable."""

    def __init__(self, cfg: BleConfig, logic: BleProvisioningLogic) -> None:
        self.cfg = cfg
        self.logic = logic
        self._server: Any = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None

    async def start(self) -> bool:
        try:
            from bless import (  # type: ignore[import-not-found]
                BlessServer,
                GATTAttributePermissions,
                GATTCharacteristicProperties,
            )
        except ImportError:
            log.warning("BLE provisioning disabled: 'bless' is not installed (pip install bless)")
            return False
        try:
            self._loop = asyncio.get_running_loop()
            server = BlessServer(name=self.cfg.name, loop=self._loop)
            server.read_request_func = self._on_read
            server.write_request_func = self._on_write
            props = GATTCharacteristicProperties
            perms = GATTAttributePermissions
            writable = props.write | props.write_without_response
            await server.add_new_service(self.cfg.service_uuid)
            await server.add_new_characteristic(
                self.cfg.service_uuid, self.cfg.ssid_uuid, props.read | writable, bytearray(),
                perms.readable | perms.writeable,
            )
            await server.add_new_characteristic(
                self.cfg.service_uuid, self.cfg.password_uuid, writable, bytearray(), perms.writeable
            )
            await server.add_new_characteristic(
                self.cfg.service_uuid, self.cfg.command_uuid, props.read | writable | props.notify,
                bytearray(self.logic.status.encode()), perms.readable | perms.writeable,
            )
            await server.start()
            self._server = server
        except Exception as exc:  # noqa: BLE001 - no adapter, BlueZ not running, permissions...
            log.warning("BLE provisioning disabled: %s", exc)
            return False
        self.logic.on_status_change = self._notify_threadsafe
        log.info("BLE GATT provisioning advertising as %r (service %s)", self.cfg.name, self.cfg.service_uuid)
        return True

    async def stop(self) -> None:
        if self._server is not None:
            try:
                await self._server.stop()
            except Exception:  # noqa: BLE001
                pass
            self._server = None

    def _on_read(self, characteristic: Any, **_kwargs: Any) -> bytearray:
        return bytearray(self.logic.handle_read(str(characteristic.uuid)))

    def _on_write(self, characteristic: Any, value: Any, **_kwargs: Any) -> None:
        self.logic.handle_write(str(characteristic.uuid), bytes(value))

    def _notify_threadsafe(self, status: str) -> None:
        if self._loop is not None and self._server is not None:
            self._loop.call_soon_threadsafe(self._notify, status)

    def _notify(self, status: str) -> None:
        try:
            char = self._server.get_characteristic(self.cfg.command_uuid)
            if char is not None:
                char.value = bytearray(status.encode("utf-8"))
                self._server.update_value(self.cfg.service_uuid, self.cfg.command_uuid)
        except Exception as exc:  # noqa: BLE001
            log.debug("BLE notify failed: %s", exc)
