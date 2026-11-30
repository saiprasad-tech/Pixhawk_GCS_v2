"""Process entry point: wires router, vehicle, camera, tracking, WiFi, BLE and the HTTP servers.

    python -m companion --config /etc/pixhawk-companion/config.yaml
    python -m companion --sim                       # udpin:0.0.0.0:14551 (simulator sends here)
    python -m companion --sim tcp:127.0.0.1:5760    # ArduPilot SITL
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import logging
import signal
import sys
from typing import Any, Iterator, Optional

import uvicorn

from . import __version__
from .api import AppContext, create_app
from .ble import BleProvisioningLogic, BleProvisioningServer
from .camera import FrameHub, SyntheticTarget
from .config import Config, ConfigError, MavlinkConfig, load_config
from .detector import NullDetector, create_detector
from .mavlink_router import (
    GcsEndpoint,
    Link,
    MavlinkRouter,
    TcpClientLink,
    TcpServerEndpoint,
    UdpInLink,
    UdpOutputEndpoint,
    UdpServerEndpoint,
    parse_connection_string,
)
from .stream import create_stream_app
from .tracking import TrackingManager
from .vehicle import Vehicle
from .wifi import WifiManager

log = logging.getLogger("companion")


class _Server(uvicorn.Server):
    """uvicorn server that leaves signal handling to us (several servers share one event loop)."""

    def install_signal_handlers(self) -> None:  # uvicorn < 0.29
        pass

    @contextlib.contextmanager
    def capture_signals(self) -> Iterator[None]:  # uvicorn >= 0.29
        yield


def parse_args(argv: Optional[list[str]] = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(
        prog="python -m companion",
        description="Pixhawk_GCS Raspberry Pi companion: MAVLink router, HTTP API, MJPEG, person follow.",
    )
    p.add_argument("-c", "--config", help="YAML config file (see config.example.yaml)")
    p.add_argument(
        "--sim",
        nargs="?",
        const="",
        metavar="CONNECTION",
        help="use a simulator/SITL link instead of the serial port. Default: mavlink.sim_connection "
        "(udpin:0.0.0.0:14551). Examples: tcp:127.0.0.1:5760, udpin:0.0.0.0:14560",
    )
    p.add_argument("--device", help="override mavlink.device, e.g. /dev/ttyACM0 (Pixhawk USB)")
    p.add_argument("--baud", type=int, help="override mavlink.baud")
    p.add_argument("--api-port", type=int, help="override api.port")
    p.add_argument("--stream-port", type=int, help="override camera.port")
    p.add_argument("--no-camera", action="store_true", help="disable camera, MJPEG and tracking")
    p.add_argument("--no-ble", action="store_true", help="disable BLE provisioning")
    p.add_argument("--log-level", choices=["DEBUG", "INFO", "WARNING", "ERROR"], help="override log_level")
    p.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    return p.parse_args(argv)


def apply_overrides(cfg: Config, args: argparse.Namespace) -> None:
    if args.device:
        cfg.mavlink.device = args.device
    if args.baud:
        cfg.mavlink.baud = args.baud
    if args.api_port:
        cfg.api.port = args.api_port
    if args.stream_port:
        cfg.camera.port = args.stream_port
    if args.no_camera:
        cfg.camera.enabled = False
    if args.no_ble:
        cfg.ble.enabled = False
    if args.log_level:
        cfg.log_level = args.log_level
    if args.sim is not None and cfg.wifi.dry_run == "auto":
        cfg.wifi.dry_run = True  # never reconfigure the dev machine's WiFi while simulating


def build_master(cfg: Config, sim: Optional[str]) -> Link:
    if sim is not None:
        return parse_connection_string(sim or cfg.mavlink.sim_connection, cfg.mavlink.baud)
    return parse_connection_string(cfg.mavlink.device, cfg.mavlink.baud)


def build_endpoints(mc: MavlinkConfig, master: Link) -> list[GcsEndpoint]:
    endpoints: list[GcsEndpoint] = []
    if mc.udp_server_port:
        if isinstance(master, UdpInLink) and master.port == mc.udp_server_port:
            log.warning("UDP server port %d is used by the master link; UDP server disabled", mc.udp_server_port)
        else:
            endpoints.append(UdpServerEndpoint(mc.udp_server_host, mc.udp_server_port, mc.udp_peer_timeout))
    for spec in mc.udp_outputs:
        host, _, port = spec.rpartition(":")
        if not host or not port.isdigit():
            raise ConfigError(f"mavlink.udp_outputs: expected host:port, got {spec!r}")
        endpoints.append(UdpOutputEndpoint(host, int(port)))
    if mc.tcp_server_port:
        if isinstance(master, TcpClientLink) and master.port == mc.tcp_server_port and master.host in (
            "127.0.0.1", "localhost", "0.0.0.0"
        ):
            log.warning("TCP port %d belongs to the local simulator; TCP server disabled", mc.tcp_server_port)
        else:
            endpoints.append(TcpServerEndpoint(mc.tcp_server_host, mc.tcp_server_port, mc.tcp_max_clients))
    return endpoints


class Companion:
    """Owns every component and runs the HTTP servers in one asyncio loop."""

    def __init__(self, cfg: Config, sim: Optional[str] = None) -> None:
        self.cfg = cfg
        mc = cfg.mavlink
        master = build_master(cfg, sim)
        self.router = MavlinkRouter(master, build_endpoints(mc, master), link_timeout=mc.heartbeat_timeout)
        self.vehicle = Vehicle(mc, to_fc=self.router.send_to_master, to_gcs=self.router.send_to_gcs)
        self.router.add_listener(self.vehicle.handle_bytes)

        synthetic = SyntheticTarget() if cfg.tracking.detector.lower() == "synthetic" else None
        if synthetic is not None and cfg.camera.backend != "test":
            log.warning("tracking.detector=synthetic is meant to be used with camera.backend=test")
        self.hub = FrameHub(cfg.camera, synthetic_target=synthetic) if cfg.camera.enabled else None
        detector = create_detector(cfg.tracking, synthetic) if self.hub else NullDetector("camera disabled")
        self.tracking = TrackingManager(cfg.tracking, self.vehicle, self.hub, detector, cfg.camera.vfov_deg)
        self.wifi = WifiManager(cfg.wifi)
        self.ble_logic = BleProvisioningLogic(
            cfg.ble,
            self.wifi,
            start_tracking=lambda: self.tracking.start(),
            stop_tracking=lambda: self.tracking.stop("user_requested"),
        )
        self.ble = BleProvisioningServer(cfg.ble, self.ble_logic) if cfg.ble.enabled else None

        ctx = AppContext(
            config=cfg,
            vehicle=self.vehicle,
            wifi=self.wifi,
            tracking=self.tracking,
            router_status=self.router.status,
            camera_status=self.hub.status if self.hub else None,
        )
        self.api_app = create_app(ctx)
        self.stream_app = create_stream_app(self.hub, cfg.api.cors_origins) if self.hub else None
        self._servers: list[_Server] = []
        self._stop_event: Optional[asyncio.Event] = None

    async def run(self) -> None:
        loop = asyncio.get_running_loop()
        self._stop_event = asyncio.Event()
        self._install_signal_handlers(loop)

        self.router.start()
        self.vehicle.start()
        if self.hub is not None:
            self.hub.start()
        self.tracking.start_threads()
        if self.ble is not None:
            await self.ble.start()

        cfg = self.cfg
        specs: list[tuple[Any, str, int, str]] = [(self.api_app, cfg.api.host, cfg.api.port, "API")]
        specs += [(self.api_app, cfg.api.host, p, f"API (extra port {p})") for p in cfg.api.extra_ports]
        if self.stream_app is not None:
            specs.append((self.stream_app, cfg.camera.host, cfg.camera.port, "MJPEG"))
        tasks = [asyncio.create_task(self._serve(app, host, port, name)) for app, host, port, name in specs]
        log.info(
            "ready: API http://%s:%d/api/health  MJPEG http://%s:%d/stream.mjpeg  MAVLink master %s",
            cfg.api.host, cfg.api.port, cfg.camera.host, cfg.camera.port, self.router.master.name,
        )
        try:
            await self._stop_event.wait()
        finally:
            log.info("shutting down")
            for server in self._servers:
                server.should_exit = True
            await asyncio.gather(*tasks, return_exceptions=True)
            await self._shutdown()

    def request_stop(self) -> None:
        if self._stop_event is not None:
            self._stop_event.set()

    async def _serve(self, app: Any, host: str, port: int, name: str) -> None:
        config = uvicorn.Config(app, host=host, port=port, log_level="warning", access_log=False, lifespan="off")
        server = _Server(config)
        self._servers.append(server)
        try:
            await server.serve()
        except SystemExit:  # uvicorn calls sys.exit(1) when it cannot bind
            log.error("%s server could not listen on %s:%d (port in use or permission denied)", name, host, port)
        except Exception:  # noqa: BLE001
            log.exception("%s server crashed", name)

    def _install_signal_handlers(self, loop: asyncio.AbstractEventLoop) -> None:
        signals = [signal.SIGINT, signal.SIGTERM]
        if hasattr(signal, "SIGBREAK"):  # Windows Ctrl+Break
            signals.append(signal.SIGBREAK)
        for sig in signals:
            try:
                loop.add_signal_handler(sig, self.request_stop)
            except (NotImplementedError, RuntimeError, ValueError):  # Windows event loops
                signal.signal(sig, lambda *_: loop.call_soon_threadsafe(self.request_stop))

    async def _shutdown(self) -> None:
        self.tracking.shutdown()
        if self.ble is not None:
            await self.ble.stop()
        if self.hub is not None:
            self.hub.stop()
        self.vehicle.stop()
        self.router.stop()
        log.info("stopped")


def main(argv: Optional[list[str]] = None) -> int:
    args = parse_args(argv)
    try:
        cfg = load_config(args.config)
        apply_overrides(cfg, args)
    except ConfigError as exc:
        print(f"config error: {exc}", file=sys.stderr)
        return 2
    logging.basicConfig(
        level=getattr(logging, cfg.log_level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s",
    )
    log.info("Pixhawk companion %s starting%s", __version__, " (SIM)" if args.sim is not None else "")
    try:
        companion = Companion(cfg, args.sim)
    except (ValueError, ConfigError) as exc:
        log.error("startup failed: %s", exc)
        return 2
    try:
        asyncio.run(companion.run())
    except KeyboardInterrupt:
        pass
    return 0
