"""MAVLink router: framing and byte forwarding over real local UDP/TCP sockets."""

from __future__ import annotations

import queue
import socket
import time
from typing import Callable

import pytest
from pymavlink.dialects.v20 import ardupilotmega as mavlink

from companion.config import MavlinkConfig
from companion.mavlink_router import (
    Link,
    MavlinkFramer,
    MavlinkRouter,
    SerialLink,
    TcpClientLink,
    TcpServerEndpoint,
    UdpInLink,
    UdpOutLink,
    UdpOutputEndpoint,
    UdpServerEndpoint,
    parse_connection_string,
)
from companion.vehicle import Vehicle

LOCAL = "127.0.0.1"


def heartbeat(sysid: int = 1, compid: int = 1, mavlink1: bool = False) -> bytes:
    mav = mavlink.MAVLink(None, srcSystem=sysid, srcComponent=compid)
    msg = mav.heartbeat_encode(mavlink.MAV_TYPE_QUADROTOR, mavlink.MAV_AUTOPILOT_ARDUPILOTMEGA,
                               mavlink.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, 4, mavlink.MAV_STATE_STANDBY)
    return msg.pack(mav, force_mavlink1=mavlink1)


def command_long(sysid: int = 255, compid: int = 190, command: int = 400) -> bytes:
    mav = mavlink.MAVLink(None, srcSystem=sysid, srcComponent=compid)
    return mav.command_long_encode(1, 1, command, 0, 1, 0, 0, 0, 0, 0, 0).pack(mav)


def parse_all(data: bytes) -> list[mavlink.MAVLink_message]:
    p = mavlink.MAVLink(None)
    p.robust_parsing = True
    return p.parse_buffer(data) or []


def wait_for(pred: Callable[[], bool], timeout: float = 3.0) -> bool:
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if pred():
            return True
        time.sleep(0.01)
    return pred()


class QueueLink(Link):
    """In-memory master link standing in for the Pixhawk serial port."""

    name = "queue"

    def __init__(self) -> None:
        self.inbox: "queue.Queue[bytes]" = queue.Queue()  # FC -> router
        self.written: list[bytes] = []  # router -> FC
        self._open = False

    def open(self) -> None:
        self._open = True

    def read(self, timeout: float) -> bytes:
        try:
            return self.inbox.get(timeout=timeout)
        except queue.Empty:
            return b""

    def write(self, data: bytes) -> None:
        self.written.append(data)

    def close(self) -> None:
        self._open = False

    @property
    def is_open(self) -> bool:
        return self._open


def recv_until(sock: socket.socket, n_bytes: int, timeout: float = 3.0) -> bytes:
    sock.settimeout(timeout)
    buf = b""
    end = time.monotonic() + timeout
    while len(buf) < n_bytes and time.monotonic() < end:
        try:
            chunk = sock.recv(65536)
        except socket.timeout:
            break
        if not chunk:
            break
        buf += chunk
    return buf


@pytest.fixture
def router_factory():
    routers: list[MavlinkRouter] = []

    def make(master: Link, endpoints: list) -> MavlinkRouter:
        r = MavlinkRouter(master, endpoints, reconnect_interval=0.1)
        r.start()
        routers.append(r)
        return r

    yield make
    for r in routers:
        r.stop()


# --------------------------------------------------------------------------- framing
def test_framer_splits_v1_v2_and_partial_frames() -> None:
    hb2, hb1, cmd = heartbeat(), heartbeat(mavlink1=True), command_long()
    stream = b"\x00junk" + hb2 + hb1 + cmd
    f = MavlinkFramer()
    frames = []
    for i in range(0, len(stream), 7):  # arbitrary chunking, like serial reads
        frames += f.feed(stream[i : i + 7])
    assert frames == [hb2, hb1, cmd]
    assert f.dropped_bytes == 5 and f.pending() == 0


def test_framer_handles_signed_v2_and_bad_incompat_flags() -> None:
    hb = bytearray(heartbeat())
    hb[2] |= 0x01  # signed -> 13 extra bytes
    signed = bytes(hb) + bytes(13)
    f = MavlinkFramer()
    assert f.feed(signed) == [signed]
    bogus = b"\xfd\x09\x80"  # unknown incompat flag: not a frame start
    assert f.feed(bogus + heartbeat()) == [heartbeat()]


def test_parse_connection_strings() -> None:
    assert isinstance(parse_connection_string("udpin:0.0.0.0:14551"), UdpInLink)
    assert isinstance(parse_connection_string("udp:0.0.0.0:14551"), UdpInLink)
    assert isinstance(parse_connection_string("udpout:10.0.0.5:14550"), UdpOutLink)
    tcp = parse_connection_string("tcp:127.0.0.1:5760")
    assert isinstance(tcp, TcpClientLink) and tcp.port == 5760
    s = parse_connection_string("/dev/ttyACM0", 115200)
    assert isinstance(s, SerialLink) and s.baud == 115200
    s = parse_connection_string("/dev/serial0,57600")
    assert isinstance(s, SerialLink) and s.device == "/dev/serial0" and s.baud == 57600
    assert isinstance(parse_connection_string("COM5"), SerialLink)
    with pytest.raises(ValueError):
        parse_connection_string("bogus:thing")


# --------------------------------------------------------------------------- forwarding
def test_udp_server_forwards_both_ways(router_factory) -> None:
    master = QueueLink()
    ep = UdpServerEndpoint(LOCAL, 0)
    router_factory(master, [ep])
    gcs = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    gcs.bind((LOCAL, 0))
    try:
        cmd = command_long()
        gcs.sendto(cmd, (LOCAL, ep.port))  # phone -> Pi
        assert wait_for(lambda: master.written == [cmd])
        hb = heartbeat()
        master.inbox.put(hb[:5])  # FC bytes arrive split, as from a UART
        master.inbox.put(hb[5:])
        gcs.settimeout(3.0)
        data, _ = gcs.recvfrom(65535)
        assert data == hb  # one whole frame per datagram
    finally:
        gcs.close()


def test_tcp_server_multiple_clients_and_no_interleaving(router_factory) -> None:
    master = QueueLink()
    ep = TcpServerEndpoint(LOCAL, 0)
    router = router_factory(master, [ep])
    c1 = socket.create_connection((LOCAL, ep.port))
    c2 = socket.create_connection((LOCAL, ep.port))
    try:
        assert wait_for(lambda: ep.client_count() == 2)
        hb = heartbeat()
        master.inbox.put(hb)
        assert recv_until(c1, len(hb)) == hb
        assert recv_until(c2, len(hb)) == hb

        # A client frame split across TCP segments must not be interleaved with companion traffic.
        cmd = command_long()
        companion_frame = heartbeat(sysid=1, compid=191)
        c1.sendall(cmd[:10])
        time.sleep(0.1)
        router.send_to_master(companion_frame)
        c1.sendall(cmd[10:])
        assert wait_for(lambda: len(master.written) == 2)
        assert master.written == [companion_frame, cmd]
        msgs = parse_all(b"".join(master.written))
        assert [m.get_type() for m in msgs] == ["HEARTBEAT", "COMMAND_LONG"]
    finally:
        c1.close()
        c2.close()
    assert wait_for(lambda: ep.client_count() == 0)


def test_udp_fixed_output_and_replies(router_factory) -> None:
    master = QueueLink()
    phone = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    phone.bind((LOCAL, 0))
    phone.settimeout(3.0)
    try:
        ep = UdpOutputEndpoint(LOCAL, phone.getsockname()[1])
        router_factory(master, [ep])
        hb = heartbeat()
        master.inbox.put(hb)
        data, src = phone.recvfrom(65535)  # phone receives without sending first
        assert data == hb
        cmd = command_long()
        phone.sendto(cmd, src)  # reply goes back to the router's output socket
        assert wait_for(lambda: master.written == [cmd])
    finally:
        phone.close()


def test_udpin_master_like_sim_to_tcp_client(router_factory) -> None:
    """--sim udpin:...: a simulator sends to the Pi; replies go back to the simulator's address."""
    master = UdpInLink(LOCAL, 0)
    ep = TcpServerEndpoint(LOCAL, 0)
    router = router_factory(master, [ep])
    assert wait_for(lambda: master.is_open)
    sim = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sim.bind((LOCAL, 0))
    sim.settimeout(3.0)
    gcs = socket.create_connection((LOCAL, ep.port))
    try:
        assert wait_for(lambda: ep.client_count() == 1)
        hb = heartbeat()
        sim.sendto(hb, (LOCAL, master.port))
        assert recv_until(gcs, len(hb)) == hb
        cmd = command_long()
        gcs.sendall(cmd)
        data, _ = sim.recvfrom(65535)
        assert data == cmd
        assert router.master_connected
    finally:
        sim.close()
        gcs.close()


def test_vehicle_parses_stream_and_companion_messages_reach_fc_and_gcs(router_factory) -> None:
    master = QueueLink()
    ep = UdpServerEndpoint(LOCAL, 0)
    router = router_factory(master, [ep])
    vehicle = Vehicle(MavlinkConfig(), to_fc=router.send_to_master, to_gcs=router.send_to_gcs)
    router.add_listener(vehicle.handle_bytes)
    gcs = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    gcs.bind((LOCAL, 0))
    gcs.settimeout(3.0)
    try:
        gcs.sendto(command_long(command=511), (LOCAL, ep.port))  # register as a UDP peer
        assert wait_for(lambda: len(master.written) == 1)
        master.inbox.put(heartbeat())
        assert wait_for(vehicle.is_connected)
        assert vehicle.snapshot().mode == "GUIDED"
        gcs.recvfrom(65535)  # the forwarded FC heartbeat

        vehicle.send_heartbeat()
        hb_fc = parse_all(master.written[-1])[0]
        assert hb_fc.get_type() == "HEARTBEAT"
        assert (hb_fc.get_srcSystem(), hb_fc.get_srcComponent()) == (1, 191)
        assert hb_fc.type == mavlink.MAV_TYPE_ONBOARD_CONTROLLER
        data, _ = gcs.recvfrom(65535)  # companion heartbeat also visible to GCS apps
        assert parse_all(data)[0].get_srcComponent() == 191
    finally:
        gcs.close()


def test_router_survives_master_open_failure() -> None:
    class FailingLink(QueueLink):
        attempts = 0

        def open(self) -> None:
            FailingLink.attempts += 1
            if FailingLink.attempts < 3:
                raise OSError("no such device")
            super().open()

    master = FailingLink()
    router = MavlinkRouter(master, [], reconnect_interval=0.05)
    router.start()
    try:
        assert wait_for(lambda: master.is_open)
        master.inbox.put(heartbeat())
        assert wait_for(lambda: router.master_stats.rx_frames == 1)
    finally:
        router.stop()


def test_endpoint_bind_failure_is_not_fatal(router_factory) -> None:
    blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    blocker.bind((LOCAL, 0))
    blocker.listen(1)
    port = blocker.getsockname()[1]
    try:
        master = QueueLink()
        ok_ep = UdpServerEndpoint(LOCAL, 0)
        router = router_factory(master, [TcpServerEndpoint(LOCAL, port), ok_ep])
        assert router.active_endpoints == [ok_ep]  # TCP port taken: logged, router keeps running
    finally:
        blocker.close()
