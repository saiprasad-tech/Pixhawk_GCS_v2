"""Pure-Python MAVLink router.

One *master* link (the Pixhawk serial port, or a simulator connection) is forwarded byte-for-byte,
frame-aligned, to any number of GCS endpoints:

* ``UdpServerEndpoint``  - bound UDP port (default 14550); every peer that sends to it receives the stream.
* ``UdpOutputEndpoint``  - fixed UDP destination (unicast or broadcast); replies are forwarded back.
* ``TcpServerEndpoint``  - TCP server (default 5760) with multiple clients.

Traffic from GCS endpoints goes to the master only. Each source is re-framed independently so a frame
from one client is never interleaved with a frame from another (or with companion-generated messages).

Frames are split using the MAVLink v1/v2 header length fields only; CRCs are not checked here (the
receiving parsers do that). No messages are dropped or rewritten, so this is a drop-in for
mavlink-router / MAVProxy in the simple "one FC, many GCS" topology.
"""

from __future__ import annotations

import logging
import os
import queue
import select
import socket
import threading
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Callable, Optional

log = logging.getLogger(__name__)

MAVLINK_V1_STX = 0xFE
MAVLINK_V2_STX = 0xFD
MAVLINK_IFLAG_SIGNED = 0x01
UDP_MAX_PACKET = 65535


def _reuse_addr(sock: socket.socket) -> None:
    """Allow quick restarts on Linux. Not on Windows, where SO_REUSEADDR permits port hijacking."""
    if os.name != "nt":
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)


# --------------------------------------------------------------------------------------------------
# Framing
# --------------------------------------------------------------------------------------------------
class MavlinkFramer:
    """Split an arbitrary byte stream into complete MAVLink v1/v2 frames.

    Uses only the header (STX, payload length, incompat flags). Bytes before a start marker are
    discarded and counted in :attr:`dropped_bytes`.
    """

    def __init__(self, max_buffer: int = 65536) -> None:
        self._buf = bytearray()
        self._max_buffer = max_buffer
        self.dropped_bytes = 0

    def feed(self, data: bytes) -> list[bytes]:
        buf = self._buf
        buf += data
        frames: list[bytes] = []
        i = 0
        n = len(buf)
        while i < n:
            stx = buf[i]
            if stx != MAVLINK_V1_STX and stx != MAVLINK_V2_STX:
                i += 1
                self.dropped_bytes += 1
                continue
            if n - i < 3:
                break  # need STX + len + (flags) before we can size the frame
            payload_len = buf[i + 1]
            if stx == MAVLINK_V1_STX:
                frame_len = payload_len + 8
            else:
                incompat = buf[i + 2]
                if incompat & ~MAVLINK_IFLAG_SIGNED:
                    # Unknown incompat flag -> not a real v2 frame start; resync on next byte.
                    i += 1
                    self.dropped_bytes += 1
                    continue
                frame_len = payload_len + 12 + (13 if incompat & MAVLINK_IFLAG_SIGNED else 0)
            if n - i < frame_len:
                break
            frames.append(bytes(buf[i : i + frame_len]))
            i += frame_len
        del buf[:i]
        if len(buf) > self._max_buffer:
            self.dropped_bytes += len(buf)
            buf.clear()
        return frames

    def pending(self) -> int:
        return len(self._buf)


# --------------------------------------------------------------------------------------------------
# Master links
# --------------------------------------------------------------------------------------------------
class LinkError(OSError):
    """A master link failed and should be reopened."""


class Link(ABC):
    """A bidirectional byte link to the flight controller (or simulator)."""

    name: str = "link"

    @abstractmethod
    def open(self) -> None: ...

    @abstractmethod
    def read(self, timeout: float) -> bytes:
        """Return available bytes, or ``b""`` after ``timeout`` seconds. Raise on link failure."""

    @abstractmethod
    def write(self, data: bytes) -> None: ...

    @abstractmethod
    def close(self) -> None: ...

    @property
    @abstractmethod
    def is_open(self) -> bool: ...


class SerialLink(Link):
    """UART / USB-ACM serial link via pyserial (e.g. ``/dev/serial0`` @ 921600, ``/dev/ttyACM0``)."""

    def __init__(self, device: str, baud: int) -> None:
        self.device = device
        self.baud = baud
        self.name = f"serial:{device}@{baud}"
        self._ser = None

    def open(self) -> None:
        import serial  # pyserial

        self._ser = serial.Serial(
            self.device,
            self.baud,
            timeout=0.1,
            write_timeout=1.0,
            rtscts=False,
            dsrdtr=False,
            xonxoff=False,
        )
        log.info("opened %s", self.name)

    def read(self, timeout: float) -> bytes:
        ser = self._ser
        if ser is None:
            raise LinkError("serial port not open")
        try:
            first = ser.read(1)  # blocks up to ser.timeout
            if not first:
                return b""
            waiting = ser.in_waiting
            return first + ser.read(waiting) if waiting else first
        except Exception as exc:  # serial.SerialException, OSError on unplug
            raise LinkError(str(exc)) from exc

    def write(self, data: bytes) -> None:
        if self._ser is None:
            raise LinkError("serial port not open")
        try:
            self._ser.write(data)
        except Exception as exc:
            raise LinkError(str(exc)) from exc

    def close(self) -> None:
        if self._ser is not None:
            try:
                self._ser.close()
            except Exception:  # pragma: no cover - best effort
                pass
        self._ser = None

    @property
    def is_open(self) -> bool:
        return self._ser is not None


class UdpInLink(Link):
    """Bind a UDP port and talk to whoever sent the most recent packet (mavutil ``udpin:``)."""

    def __init__(self, host: str, port: int) -> None:
        self.host, self.port = host, port
        self.name = f"udpin:{host}:{port}"
        self._sock: Optional[socket.socket] = None
        self.peer: Optional[tuple[str, int]] = None

    def open(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        _reuse_addr(sock)
        sock.bind((self.host, self.port))
        sock.setblocking(False)
        self._sock = sock
        self.port = sock.getsockname()[1]
        log.info("listening on %s", self.name)

    def read(self, timeout: float) -> bytes:
        sock = self._sock
        if sock is None:
            raise LinkError("socket not open")
        ready, _, _ = select.select([sock], [], [], timeout)
        if not ready:
            return b""
        try:
            data, addr = sock.recvfrom(UDP_MAX_PACKET)
        except (BlockingIOError, ConnectionResetError):
            # Windows reports ICMP port-unreachable from a previous sendto as ConnectionResetError.
            return b""
        self.peer = addr
        return data

    def write(self, data: bytes) -> None:
        if self._sock is not None and self.peer is not None:
            try:
                self._sock.sendto(data, self.peer)
            except OSError as exc:
                log.debug("udpin sendto failed: %s", exc)

    def close(self) -> None:
        if self._sock is not None:
            self._sock.close()
        self._sock = None

    @property
    def is_open(self) -> bool:
        return self._sock is not None


class UdpOutLink(Link):
    """Send to a fixed UDP address and accept replies (mavutil ``udpout:`` / ``udpbcast:``)."""

    def __init__(self, host: str, port: int, broadcast: bool = False) -> None:
        self.host, self.port, self.broadcast = host, port, broadcast
        self.name = f"udpout:{host}:{port}"
        self._sock: Optional[socket.socket] = None

    def open(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        if self.broadcast or self.host.endswith(".255"):
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", 0))
        sock.setblocking(False)
        self._sock = sock

    def read(self, timeout: float) -> bytes:
        sock = self._sock
        if sock is None:
            raise LinkError("socket not open")
        ready, _, _ = select.select([sock], [], [], timeout)
        if not ready:
            return b""
        try:
            data, _ = sock.recvfrom(UDP_MAX_PACKET)
        except (BlockingIOError, ConnectionResetError):
            return b""
        return data

    def write(self, data: bytes) -> None:
        if self._sock is not None:
            try:
                self._sock.sendto(data, (self.host, self.port))
            except OSError as exc:
                log.debug("udpout sendto failed: %s", exc)

    def close(self) -> None:
        if self._sock is not None:
            self._sock.close()
        self._sock = None

    @property
    def is_open(self) -> bool:
        return self._sock is not None


class TcpClientLink(Link):
    """TCP client link, e.g. ArduPilot SITL ``tcp:127.0.0.1:5760``."""

    def __init__(self, host: str, port: int) -> None:
        self.host, self.port = host, port
        self.name = f"tcp:{host}:{port}"
        self._sock: Optional[socket.socket] = None

    def open(self) -> None:
        sock = socket.create_connection((self.host, self.port), timeout=5.0)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.settimeout(None)
        self._sock = sock
        log.info("connected %s", self.name)

    def read(self, timeout: float) -> bytes:
        sock = self._sock
        if sock is None:
            raise LinkError("socket not open")
        ready, _, _ = select.select([sock], [], [], timeout)
        if not ready:
            return b""
        try:
            data = sock.recv(65536)
        except OSError as exc:
            raise LinkError(str(exc)) from exc
        if not data:
            raise LinkError("connection closed by peer")
        return data

    def write(self, data: bytes) -> None:
        if self._sock is None:
            raise LinkError("socket not open")
        try:
            self._sock.sendall(data)
        except OSError as exc:
            raise LinkError(str(exc)) from exc

    def close(self) -> None:
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
        self._sock = None

    @property
    def is_open(self) -> bool:
        return self._sock is not None


def _split_host_port(spec: str) -> tuple[str, int]:
    host, sep, port = spec.rpartition(":")
    if not sep or not host or not port.isdigit():
        raise ValueError(f"expected host:port, got {spec!r}")
    return host, int(port)


def parse_connection_string(conn: str, baud: int = 921600) -> Link:
    """Create a master :class:`Link` from a mavutil-style connection string.

    Supported: ``udpin:H:P``, ``udp:H:P`` (same as udpin, like mavutil), ``udpout:H:P``,
    ``udpbcast:H:P``, ``tcp:H:P``, and serial devices (``/dev/ttyACM0``, ``COM3``, ``/dev/serial0,115200``).
    """
    conn = conn.strip()
    lower = conn.lower()
    for prefix in ("udpin:", "udp:"):
        if lower.startswith(prefix):
            return UdpInLink(*_split_host_port(conn[len(prefix) :]))
    if lower.startswith("udpout:"):
        return UdpOutLink(*_split_host_port(conn[len("udpout:") :]))
    if lower.startswith("udpbcast:"):
        host, port = _split_host_port(conn[len("udpbcast:") :])
        return UdpOutLink(host, port, broadcast=True)
    if lower.startswith("tcp:"):
        return TcpClientLink(*_split_host_port(conn[len("tcp:") :]))
    if lower.startswith("serial:"):
        conn = conn[len("serial:") :]
    elif ":" in conn and not conn.startswith("/") and not conn.upper().startswith("COM"):
        # Device paths like /dev/serial/by-path/...:1.0 may contain colons; anything else is unknown.
        raise ValueError(f"unsupported connection string: {conn!r}")
    device, sep, baud_str = conn.partition(",")
    if sep:
        if not baud_str.strip().isdigit():
            raise ValueError(f"invalid baud rate in {conn!r}")
        baud = int(baud_str)
    return SerialLink(device, baud)


# --------------------------------------------------------------------------------------------------
# GCS endpoints
# --------------------------------------------------------------------------------------------------
@dataclass
class EndpointStats:
    rx_bytes: int = 0
    rx_frames: int = 0
    tx_bytes: int = 0
    tx_frames: int = 0
    dropped_frames: int = 0

    def as_dict(self) -> dict[str, int]:
        return dict(self.__dict__)


FrameSink = Callable[[list[bytes], "GcsEndpoint"], None]


class GcsEndpoint(ABC):
    """An endpoint on the ground side of the router."""

    name: str = "endpoint"

    def __init__(self) -> None:
        self.stats = EndpointStats()
        self._sink: Optional[FrameSink] = None
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []

    def start(self, sink: FrameSink) -> None:
        self._sink = sink
        self._stop.clear()
        self._open()

    def _spawn(self, target: Callable[[], None], name: str) -> None:
        t = threading.Thread(target=target, name=name, daemon=True)
        t.start()
        self._threads.append(t)

    def _deliver(self, frames: list[bytes]) -> None:
        if frames and self._sink is not None:
            self.stats.rx_frames += len(frames)
            self._sink(frames, self)

    @abstractmethod
    def _open(self) -> None: ...

    @abstractmethod
    def send(self, frame: bytes) -> None:
        """Send one frame (FC -> GCS). Must never block for long."""

    def stop(self) -> None:
        self._stop.set()
        self._close()
        for t in self._threads:
            t.join(timeout=2.0)
        self._threads.clear()

    @abstractmethod
    def _close(self) -> None: ...

    def describe(self) -> dict[str, object]:
        return {"name": self.name, **self.stats.as_dict()}


class UdpServerEndpoint(GcsEndpoint):
    """Bound UDP port; any peer that sends to it becomes a destination until it goes quiet."""

    def __init__(self, host: str = "0.0.0.0", port: int = 14550, peer_timeout: float = 15.0) -> None:
        super().__init__()
        self.host, self.port, self.peer_timeout = host, port, peer_timeout
        self.name = f"udp-server:{host}:{port}"
        self._sock: Optional[socket.socket] = None
        self._peers: dict[tuple[str, int], float] = {}
        self._framers: dict[tuple[str, int], MavlinkFramer] = {}
        self._lock = threading.Lock()

    def _open(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        _reuse_addr(sock)
        sock.bind((self.host, self.port))
        self._sock = sock
        self.port = sock.getsockname()[1]
        self.name = f"udp-server:{self.host}:{self.port}"
        self._spawn(self._rx_loop, "udp-server-rx")

    def _rx_loop(self) -> None:
        sock = self._sock
        assert sock is not None
        while not self._stop.is_set():
            try:
                ready, _, _ = select.select([sock], [], [], 0.2)
                if not ready:
                    continue
                data, addr = sock.recvfrom(UDP_MAX_PACKET)
            except ConnectionResetError:
                continue  # Windows ICMP port unreachable
            except OSError:
                if self._stop.is_set():
                    return
                time.sleep(0.1)
                continue
            self.stats.rx_bytes += len(data)
            with self._lock:
                if addr not in self._peers:
                    log.info("%s: new peer %s:%d", self.name, addr[0], addr[1])
                self._peers[addr] = time.monotonic()
                framer = self._framers.setdefault(addr, MavlinkFramer())
                frames = framer.feed(data)
            self._deliver(frames)

    def peers(self) -> list[tuple[str, int]]:
        now = time.monotonic()
        with self._lock:
            for addr, seen in list(self._peers.items()):
                if now - seen > self.peer_timeout:
                    log.info("%s: peer %s:%d timed out", self.name, addr[0], addr[1])
                    del self._peers[addr]
                    self._framers.pop(addr, None)
            return list(self._peers)

    def send(self, frame: bytes) -> None:
        sock = self._sock
        if sock is None:
            return
        for addr in self.peers():
            try:
                sock.sendto(frame, addr)
                self.stats.tx_bytes += len(frame)
                self.stats.tx_frames += 1
            except OSError:
                self.stats.dropped_frames += 1

    def _close(self) -> None:
        if self._sock is not None:
            self._sock.close()
        self._sock = None

    def describe(self) -> dict[str, object]:
        d = super().describe()
        d["peers"] = [f"{h}:{p}" for h, p in self.peers()]
        return d


class UdpOutputEndpoint(GcsEndpoint):
    """Fixed UDP destination (e.g. phone 192.168.4.2:14550 or 192.168.4.255:14550 broadcast)."""

    def __init__(self, host: str, port: int) -> None:
        super().__init__()
        self.host, self.port = host, port
        self.name = f"udp-out:{host}:{port}"
        self._sock: Optional[socket.socket] = None
        self._framer = MavlinkFramer()

    def _open(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        if self.host.endswith(".255"):
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", 0))
        self._sock = sock
        self._spawn(self._rx_loop, "udp-out-rx")

    def _rx_loop(self) -> None:
        sock = self._sock
        assert sock is not None
        while not self._stop.is_set():
            try:
                ready, _, _ = select.select([sock], [], [], 0.2)
                if not ready:
                    continue
                data, _ = sock.recvfrom(UDP_MAX_PACKET)
            except ConnectionResetError:
                continue
            except OSError:
                if self._stop.is_set():
                    return
                time.sleep(0.1)
                continue
            self.stats.rx_bytes += len(data)
            self._deliver(self._framer.feed(data))

    def send(self, frame: bytes) -> None:
        sock = self._sock
        if sock is None:
            return
        try:
            sock.sendto(frame, (self.host, self.port))
            self.stats.tx_bytes += len(frame)
            self.stats.tx_frames += 1
        except OSError:
            self.stats.dropped_frames += 1

    def _close(self) -> None:
        if self._sock is not None:
            self._sock.close()
        self._sock = None


class _TcpClient:
    """One connected TCP GCS client with its own reader thread and bounded send queue."""

    def __init__(self, sock: socket.socket, addr: tuple[str, int], endpoint: "TcpServerEndpoint") -> None:
        self.sock, self.addr, self.endpoint = sock, addr, endpoint
        self.queue: "queue.Queue[Optional[bytes]]" = queue.Queue(maxsize=512)
        self.framer = MavlinkFramer()
        self.alive = True

    def start(self) -> None:
        threading.Thread(target=self._reader, name=f"tcp-rx-{self.addr[1]}", daemon=True).start()
        threading.Thread(target=self._writer, name=f"tcp-tx-{self.addr[1]}", daemon=True).start()

    def _reader(self) -> None:
        try:
            while self.alive:
                data = self.sock.recv(65536)
                if not data:
                    break
                self.endpoint.stats.rx_bytes += len(data)
                self.endpoint._deliver(self.framer.feed(data))
        except OSError:
            pass
        self.close()

    def _writer(self) -> None:
        try:
            while self.alive:
                item = self.queue.get()
                if item is None:
                    break
                self.sock.sendall(item)
                self.endpoint.stats.tx_bytes += len(item)
                self.endpoint.stats.tx_frames += 1
        except OSError:
            pass
        self.close()

    def send(self, frame: bytes) -> None:
        if not self.alive:
            return
        try:
            self.queue.put_nowait(frame)
        except queue.Full:
            self.endpoint.stats.dropped_frames += 1  # slow client: drop rather than stall the router

    def close(self) -> None:
        if not self.alive:
            return
        self.alive = False
        try:
            self.queue.put_nowait(None)
        except queue.Full:
            pass
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass
        self.endpoint._remove_client(self)


class TcpServerEndpoint(GcsEndpoint):
    """TCP server accepting multiple GCS clients (default port 5760)."""

    def __init__(self, host: str = "0.0.0.0", port: int = 5760, max_clients: int = 8) -> None:
        super().__init__()
        self.host, self.port, self.max_clients = host, port, max_clients
        self.name = f"tcp-server:{host}:{port}"
        self._sock: Optional[socket.socket] = None
        self._clients: list[_TcpClient] = []
        self._lock = threading.Lock()

    def _open(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        _reuse_addr(sock)
        sock.bind((self.host, self.port))
        sock.listen(self.max_clients)
        self._sock = sock
        self.port = sock.getsockname()[1]
        self.name = f"tcp-server:{self.host}:{self.port}"
        self._spawn(self._accept_loop, "tcp-accept")

    def _accept_loop(self) -> None:
        sock = self._sock
        assert sock is not None
        while not self._stop.is_set():
            try:
                ready, _, _ = select.select([sock], [], [], 0.2)
                if not ready:
                    continue
                conn, addr = sock.accept()
            except OSError:
                if self._stop.is_set():
                    return
                time.sleep(0.1)
                continue
            with self._lock:
                if len(self._clients) >= self.max_clients:
                    log.warning("%s: rejecting %s, max clients reached", self.name, addr)
                    conn.close()
                    continue
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                client = _TcpClient(conn, addr, self)
                self._clients.append(client)
            log.info("%s: client connected %s:%d", self.name, addr[0], addr[1])
            client.start()

    def _remove_client(self, client: _TcpClient) -> None:
        with self._lock:
            if client in self._clients:
                self._clients.remove(client)
                log.info("%s: client disconnected %s:%d", self.name, client.addr[0], client.addr[1])

    def client_count(self) -> int:
        with self._lock:
            return len(self._clients)

    def send(self, frame: bytes) -> None:
        with self._lock:
            clients = list(self._clients)
        for c in clients:
            c.send(frame)

    def _close(self) -> None:
        if self._sock is not None:
            self._sock.close()
        self._sock = None
        with self._lock:
            clients = list(self._clients)
        for c in clients:
            c.close()

    def describe(self) -> dict[str, object]:
        d = super().describe()
        d["clients"] = self.client_count()
        return d


# --------------------------------------------------------------------------------------------------
# Router
# --------------------------------------------------------------------------------------------------
FcListener = Callable[[bytes], None]


class MavlinkRouter:
    """Forward frames between the master link and GCS endpoints; feed FC frames to listeners."""

    def __init__(
        self,
        master: Link,
        endpoints: Optional[list[GcsEndpoint]] = None,
        reconnect_interval: float = 2.0,
        link_timeout: float = 3.0,
    ) -> None:
        self.master = master
        self.endpoints: list[GcsEndpoint] = list(endpoints or [])
        self.reconnect_interval = reconnect_interval
        self.link_timeout = link_timeout
        self.master_stats = EndpointStats()
        self._listeners: list[FcListener] = []
        self._master_lock = threading.Lock()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._framer = MavlinkFramer()
        self._last_rx: Optional[float] = None
        self._last_error: Optional[str] = None
        self.active_endpoints: list[GcsEndpoint] = []

    # ----- lifecycle -----
    def add_listener(self, listener: FcListener) -> None:
        self._listeners.append(listener)

    def start(self) -> None:
        self._stop.clear()
        for ep in self.endpoints:
            try:
                ep.start(self._from_gcs)
                self.active_endpoints.append(ep)
                log.info("router endpoint up: %s", ep.name)
            except OSError as exc:
                log.error("router endpoint %s failed to start: %s (continuing without it)", ep.name, exc)
        self._thread = threading.Thread(target=self._master_loop, name="mavlink-master", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)
        for ep in self.active_endpoints:
            ep.stop()
        self.active_endpoints.clear()
        with self._master_lock:
            self.master.close()

    # ----- data paths -----
    def _master_loop(self) -> None:
        while not self._stop.is_set():
            if not self.master.is_open:
                try:
                    with self._master_lock:
                        self.master.open()
                    self._framer = MavlinkFramer()
                    self._last_error = None
                except Exception as exc:  # noqa: BLE001 - any open failure -> retry later
                    if self._last_error != str(exc):
                        log.warning("master link %s unavailable: %s (retrying)", self.master.name, exc)
                    self._last_error = str(exc)
                    self._stop.wait(self.reconnect_interval)
                    continue
            try:
                data = self.master.read(0.1)
            except Exception as exc:  # noqa: BLE001
                log.warning("master link %s error: %s (reconnecting)", self.master.name, exc)
                self._last_error = str(exc)
                with self._master_lock:
                    self.master.close()
                self._stop.wait(self.reconnect_interval)
                continue
            if not data:
                continue
            self._last_rx = time.monotonic()
            self.master_stats.rx_bytes += len(data)
            for frame in self._framer.feed(data):
                self.master_stats.rx_frames += 1
                self.send_to_gcs(frame)
                for listener in self._listeners:
                    try:
                        listener(frame)
                    except Exception:  # noqa: BLE001 - a listener bug must not stop routing
                        log.exception("router listener failed")

    def _from_gcs(self, frames: list[bytes], source: GcsEndpoint) -> None:
        self.send_to_master(b"".join(frames), frame_count=len(frames))

    def send_to_master(self, data: bytes, frame_count: int = 1) -> bool:
        """Write complete frame(s) to the FC. Thread-safe. Returns False if the link is down."""
        with self._master_lock:
            if not self.master.is_open:
                self.master_stats.dropped_frames += frame_count
                return False
            try:
                self.master.write(data)
            except Exception as exc:  # noqa: BLE001
                log.warning("master write failed: %s", exc)
                self.master_stats.dropped_frames += frame_count
                return False
        self.master_stats.tx_bytes += len(data)
        self.master_stats.tx_frames += frame_count
        return True

    def send_to_gcs(self, frame: bytes) -> None:
        for ep in self.active_endpoints:
            try:
                ep.send(frame)
            except Exception:  # noqa: BLE001
                log.exception("endpoint %s send failed", ep.name)

    # ----- status -----
    @property
    def master_connected(self) -> bool:
        return (
            self.master.is_open
            and self._last_rx is not None
            and time.monotonic() - self._last_rx < self.link_timeout
        )

    def status(self) -> dict[str, object]:
        return {
            "master": self.master.name,
            "master_open": self.master.is_open,
            "master_receiving": self.master_connected,
            "master_error": self._last_error,
            "master_stats": self.master_stats.as_dict(),
            "endpoints": [ep.describe() for ep in self.active_endpoints],
        }
