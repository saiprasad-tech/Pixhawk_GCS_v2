#!/usr/bin/env python3
"""radio_sim.py: a simulated telemetry link between a vehicle (or SITL) and a ground station.

Real links are not a clean TCP socket. A 433/915 MHz SiK radio at 57600 baud moves about
5 KB/s shared by both directions, delivers bytes in bursts, loses whole radio frames,
flips bits at range and drops data when its buffer overflows. A WiFi bridge (ESP8266/ESP32)
adds jitter and datagram loss; an HC-05 adds latency. This proxy reproduces those effects
so the app can be tested the way it will be used, without the hardware.

    python tools/radio_sim.py --vehicle tcp:127.0.0.1:5762 --gcs tcpin:0.0.0.0:5770 --profile sik
    python tools/radio_sim.py --vehicle tcp:127.0.0.1:5762 --gcs udpout:192.168.1.50:14550 --profile wifi

Control port (``--control 127.0.0.1:5799``), one command per line, answer is one JSON line:
    cut SECONDS        drop everything in both directions (flying behind a hill, radio unplugged)
    profile NAME       switch link profile on the fly
    set KEY VALUE      change one profile value, e.g. "set loss 0.2"
    stats              counters so far
"""
from __future__ import annotations

import argparse
import collections
import json
import os
import random
import socket
import sys
import threading
import time

os.environ.setdefault("MAVLINK20", "1")

PROFILES: dict[str, dict] = {
    # No limits at all: a plain proxy.
    "perfect": dict(serial_baud=0, air_bps=0, latency_ms=0, jitter_ms=0, loss=0.0, burst=1,
                    ber=0.0, buffer=1 << 20, frame=4096, radio_status=False, rssi=0, mavlink_framing=False),
    # SiK 3DR/Holybro radio, SERIAL_SPEED=57, AIR_SPEED=64, ECC off, MAVLINK=1 (packet-aligned
    # frames, RADIO_STATUS injected between packets), close range.
    "sik": dict(serial_baud=57600, air_bps=64000, latency_ms=30, jitter_ms=25, loss=0.01, burst=3,
                ber=1e-5, buffer=2048, frame=252, radio_status=True, rssi=180, mavlink_framing=True),
    # Same radio near the edge of its range: lossy, bursty, noisy.
    "sik-range": dict(serial_baud=57600, air_bps=64000, latency_ms=60, jitter_ms=80, loss=0.08, burst=6,
                      ber=6e-5, buffer=2048, frame=252, radio_status=True, rssi=70, mavlink_framing=True),
    # ESP8266/ESP32 MAVLink WiFi bridge on SERIAL2 at 921600, phone on the bridge's access point.
    "wifi": dict(serial_baud=921600, air_bps=0, latency_ms=6, jitter_ms=20, loss=0.01, burst=2,
                 ber=0.0, buffer=16384, frame=1400, radio_status=False, rssi=0, mavlink_framing=True),
    # HC-05/HC-06 Bluetooth SPP at 57600: reliable but slow and laggy.
    "bt": dict(serial_baud=57600, air_bps=0, latency_ms=25, jitter_ms=40, loss=0.0, burst=1,
               ber=0.0, buffer=4096, frame=127, radio_status=False, rssi=0, mavlink_framing=False),
}


# ----------------------------------------------------------------------------- endpoints

class Endpoint:
    """One side of the proxy. read() returns bytes (b"" when idle), write() never raises."""

    def __init__(self, spec: str, name: str):
        self.spec, self.name = spec, name
        kind, host, port = spec.split(":")
        self.kind, self.addr = kind, (host, int(port))
        self.sock: socket.socket | None = None
        self.peer = None
        self.lock = threading.Lock()
        if kind == "tcpin":
            self.server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self.server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.server.bind(self.addr)
            self.server.listen(4)
            self.server.settimeout(0.2)
        elif kind in ("udpin", "udpout"):
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(self.addr if kind == "udpin" else ("0.0.0.0", 0))
            s.settimeout(0.2)
            self.sock = s
            if kind == "udpout":
                self.peer = self.addr
        elif kind != "tcp":
            raise SystemExit(f"unknown endpoint {spec!r} (tcp, tcpin, udpin, udpout)")

    def _ensure(self):
        if self.kind == "tcp" and self.sock is None:
            try:
                s = socket.create_connection(self.addr, timeout=2)
                s.settimeout(0.2)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                self.sock = s
                log(f"{self.name}: connected to {self.spec}")
            except OSError:
                time.sleep(0.5)
        elif self.kind == "tcpin":
            try:
                c, a = self.server.accept()
            except (socket.timeout, OSError):
                return
            c.settimeout(0.2)
            c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            with self.lock:
                if self.sock:
                    try:
                        self.sock.close()
                    except OSError:
                        pass
                self.sock = c
            log(f"{self.name}: client {a[0]}:{a[1]} connected")

    def read(self) -> bytes:
        self._ensure()
        s = self.sock
        if s is None:
            time.sleep(0.05)
            return b""
        try:
            if self.kind in ("udpin", "udpout"):
                data, a = s.recvfrom(65536)
                if self.kind == "udpin":
                    self.peer = a
                return data
            data = s.recv(4096)
            if not data:
                raise OSError("closed")
            return data
        except socket.timeout:
            return b""
        except OSError:
            if self.kind in ("tcp", "tcpin"):
                log(f"{self.name}: disconnected")
                with self.lock:
                    if self.sock is s:
                        self.sock = None
                try:
                    s.close()
                except OSError:
                    pass
            return b""

    def write(self, data: bytes):
        s = self.sock
        if s is None or not data:
            return
        try:
            if self.kind in ("udpin", "udpout"):
                if self.peer:
                    s.sendto(data, self.peer)
            else:
                s.sendall(data)
        except OSError:
            pass


# ----------------------------------------------------------------------------- the link

class Direction:
    def __init__(self, name: str):
        self.name = name
        self.fifo = bytearray()
        self.pending: collections.deque[tuple[float, bytes]] = collections.deque()
        self.last_due = 0.0
        self.serial_tokens = 0.0
        self.bad_state = False
        self.c = dict(in_bytes=0, out_bytes=0, frames=0, lost_frames=0, corrupted_frames=0,
                      overflow_bytes=0, cut_bytes=0)


class RadioLink:
    def __init__(self, vehicle: Endpoint, gcs: Endpoint, profile: str, seed: int | None, quiet: bool):
        self.vehicle, self.gcs = vehicle, gcs
        self.p = dict(PROFILES[profile])
        self.profile = profile
        self.rng = random.Random(seed)
        self.lock = threading.Lock()
        self.down = Direction("down")  # vehicle -> gcs
        self.up = Direction("up")      # gcs -> vehicle
        self.cut_until = 0.0
        self.air_tokens = 0.0
        self.quiet = quiet
        self.started = time.time()
        self._mav = None

    # --- inputs
    def feed(self, d: Direction, data: bytes):
        with self.lock:
            d.c["in_bytes"] += len(data)
            room = self.p["buffer"] - len(d.fifo)
            if len(data) > room:  # the radio's serial buffer is full: excess bytes are lost
                d.c["overflow_bytes"] += len(data) - max(room, 0)
                data = data[:max(room, 0)]
            d.fifo += data

    # --- the air
    def _lost(self, d: Direction) -> bool:
        loss, burst = self.p["loss"], max(1.0, self.p["burst"])
        if loss <= 0:
            return False
        # Gilbert-Elliott: losses come in bursts of `burst` frames on average, `loss` overall.
        p_bg = 1.0 / burst
        p_gb = min(1.0, loss * p_bg / max(1e-9, 1 - loss))
        if d.bad_state:
            d.bad_state = self.rng.random() >= p_bg
        else:
            d.bad_state = self.rng.random() < p_gb
        return d.bad_state

    def _corrupt(self, frame: bytes) -> bytes:
        ber = self.p["ber"]
        if ber <= 0:
            return frame
        flips = self.rng.binomialvariate(len(frame) * 8, ber) if hasattr(self.rng, "binomialvariate") \
            else sum(1 for _ in range(len(frame) * 8) if self.rng.random() < ber)
        if not flips:
            return frame
        b = bytearray(frame)
        for _ in range(flips):
            i = self.rng.randrange(len(b))
            b[i] ^= 1 << self.rng.randrange(8)
        return bytes(b)

    def tick(self, dt: float):
        now = time.time()
        p = self.p
        with self.lock:
            if p["air_bps"]:
                cap = p["air_bps"] / 8 * 0.75  # framing, preamble, TDM turnaround
                self.air_tokens = min(self.air_tokens + cap * dt, cap * 0.05 + p["frame"])
            order = (self.down, self.up) if int(now * 20) % 2 else (self.up, self.down)
            for d in order:
                if p["serial_baud"]:
                    rate = p["serial_baud"] / 10
                    d.serial_tokens = min(d.serial_tokens + rate * dt, rate * 0.05 + p["frame"])
                while d.fifo:
                    limit = min(len(d.fifo), p["frame"])
                    if p["serial_baud"]:
                        limit = min(limit, int(d.serial_tokens))
                    if p["air_bps"]:
                        limit = min(limit, int(self.air_tokens))
                    n = self._take(d, limit)
                    if n <= 0:
                        break
                    frame = bytes(d.fifo[:n])
                    del d.fifo[:n]
                    if p["serial_baud"]:
                        d.serial_tokens -= n
                    if p["air_bps"]:
                        self.air_tokens -= n
                    d.c["frames"] += 1
                    if now < self.cut_until:
                        d.c["cut_bytes"] += n
                        continue
                    if self._lost(d):
                        d.c["lost_frames"] += 1
                        continue
                    out = self._corrupt(frame)
                    if out != frame:
                        d.c["corrupted_frames"] += 1
                    due = now + (p["latency_ms"] + self.rng.random() * p["jitter_ms"]) / 1000
                    due = max(due, d.last_due)  # a radio never reorders
                    d.last_due = due
                    d.pending.append((due, out))
        self._deliver(self.down, self.gcs, now)
        self._deliver(self.up, self.vehicle, now)

    def _take(self, d: Direction, limit: int) -> int:
        """Bytes from the front of the FIFO for the next radio frame. With MAVLink framing (SiK
        MAVLINK=1, WiFi bridges) frames hold whole packets, so a lost frame loses whole messages."""
        if limit <= 0 or not self.p.get("mavlink_framing"):
            return max(0, limit)
        buf, i = d.fifo, 0
        while i < len(buf):
            n = packet_len(buf, i)
            if n is None:
                break  # rest of the packet still on its way over the serial port
            if i + n > limit:
                if i == 0 and n > self.p["frame"]:
                    return limit  # bigger than a radio frame: split it
                break
            i += n
        return i

    def _deliver(self, d: Direction, dst: Endpoint, now: float):
        out = bytearray()
        with self.lock:
            while d.pending and d.pending[0][0] <= now:
                out += d.pending.popleft()[1]
            d.c["out_bytes"] += len(out)
        if out:
            dst.write(bytes(out))

    # --- RADIO_STATUS, like a SiK radio injects on both serial ports once a second
    def radio_status(self):
        if not self.p["radio_status"] or time.time() < self.cut_until:
            return
        if self._mav is None:
            from pymavlink.dialects.v20 import ardupilotmega as mavlink
            # one encoder per radio, so each side sees consecutive sequence numbers
            self._mav = {id(self.vehicle): mavlink.MAVLink(None, srcSystem=51, srcComponent=68),
                         id(self.gcs): mavlink.MAVLink(None, srcSystem=51, srcComponent=68)}
        p = self.p
        jitter = lambda v: max(0, min(254, int(v + self.rng.gauss(0, 6))))
        # Each radio reports its own transmit buffer: the air radio on the flight controller sends
        # the downlink, and ArduPilot slows its streams when that buffer fills (adaptive flow control).
        for tx, rx, dst in ((self.down, self.up, self.vehicle), (self.up, self.down, self.gcs)):
            with self.lock:
                free = max(0, 100 - int(100 * len(tx.fifo) / max(1, p["buffer"])))
                errors = min(65535, rx.c["corrupted_frames"])
            mav = self._mav[id(dst)]
            msg = mav.radio_status_encode(jitter(p["rssi"]), jitter(p["rssi"] - 8), free,
                                          jitter(40), jitter(42), errors, 0)
            dst.write(msg.pack(mav))
            mav.seq = (mav.seq + 1) % 256

    def stats(self) -> dict:
        with self.lock:
            return dict(profile=self.profile, uptime=round(time.time() - self.started, 1),
                        cut_active=time.time() < self.cut_until,
                        down=dict(self.down.c), up=dict(self.up.c))


def packet_len(buf, i: int):
    """Length of the MAVLink packet starting at buf[i], None if not all of it has arrived yet,
    1 for a stray byte that is not a packet start."""
    b = buf[i]
    if b == 0xFD:  # MAVLink 2: header 10 + CRC 2 (+ signature 13)
        if len(buf) - i < 3:
            return None
        n = buf[i + 1] + 12 + (13 if buf[i + 2] & 0x01 else 0)
    elif b == 0xFE:  # MAVLink 1: header 6 + CRC 2
        if len(buf) - i < 2:
            return None
        n = buf[i + 1] + 8
    else:
        return 1
    return n if len(buf) - i >= n else None


def log(s: str):
    print(time.strftime("%H:%M:%S"), s, flush=True)


# ----------------------------------------------------------------------------- control port

def control_server(link: RadioLink, spec: str):
    host, port = spec.rsplit(":", 1)
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, int(port)))
    srv.listen(4)

    def handle(c: socket.socket):
        f = c.makefile("rw", encoding="utf-8", newline="\n")
        for line in f:
            parts = line.split()
            if not parts:
                continue
            try:
                cmd = parts[0].lower()
                if cmd == "cut":
                    secs = float(parts[1])
                    link.cut_until = time.time() + secs
                    log(f"control: link cut for {secs:g} s")
                    ans = dict(ok=True, cut=secs)
                elif cmd == "profile":
                    with link.lock:
                        link.p = dict(PROFILES[parts[1]])
                        link.profile = parts[1]
                    log(f"control: profile {parts[1]}")
                    ans = dict(ok=True, profile=parts[1])
                elif cmd == "set":
                    with link.lock:
                        old = link.p[parts[1]]
                        link.p[parts[1]] = type(old)(float(parts[2])) if not isinstance(old, bool) else parts[2] == "1"
                    ans = dict(ok=True, key=parts[1], value=link.p[parts[1]])
                elif cmd == "stats":
                    ans = dict(ok=True, **link.stats())
                else:
                    ans = dict(ok=False, error=f"unknown command {cmd}")
            except Exception as e:  # noqa: BLE001 - report anything back to the caller
                ans = dict(ok=False, error=str(e))
            f.write(json.dumps(ans) + "\n")
            f.flush()
        c.close()

    while True:
        c, _ = srv.accept()
        threading.Thread(target=handle, args=(c,), daemon=True).start()


# ----------------------------------------------------------------------------- main

def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--vehicle", default="tcp:127.0.0.1:5762", help="vehicle side: tcp:, tcpin:, udpin:, udpout:")
    ap.add_argument("--gcs", default="tcpin:0.0.0.0:5770", help="ground station side")
    ap.add_argument("--profile", default="sik", choices=sorted(PROFILES))
    ap.add_argument("--control", help="HOST:PORT for the control port")
    ap.add_argument("--seed", type=int)
    ap.add_argument("--stats-every", type=float, default=10.0, help="seconds between console stats (0 = off)")
    a = ap.parse_args(argv)

    vehicle = Endpoint(a.vehicle, "vehicle")
    gcs = Endpoint(a.gcs, "gcs")
    link = RadioLink(vehicle, gcs, a.profile, a.seed, quiet=False)
    log(f"radio_sim: {a.vehicle} <-> {a.gcs}, profile {a.profile}: {PROFILES[a.profile]}")

    def pump(src: Endpoint, d: Direction):
        while True:
            data = src.read()
            if data:
                link.feed(d, data)

    threading.Thread(target=pump, args=(vehicle, link.down), daemon=True).start()
    threading.Thread(target=pump, args=(gcs, link.up), daemon=True).start()
    if a.control:
        threading.Thread(target=control_server, args=(link, a.control), daemon=True).start()
        log(f"control port on {a.control}")

    last, last_status, last_stats = time.time(), 0.0, time.time()
    prev = link.stats()
    try:
        while True:
            time.sleep(0.004)
            now = time.time()
            link.tick(now - last)
            last = now
            if now - last_status >= 1.0:
                last_status = now
                link.radio_status()
            if a.stats_every and now - last_stats >= a.stats_every:
                s = link.stats()
                dt = now - last_stats
                last_stats = now
                def rate(k, side): return (s[side][k] - prev[side][k]) / dt
                log("down %5.0f B/s (lost %d, corrupt %d, overflow %d B) | up %4.0f B/s (lost %d)%s" % (
                    rate("out_bytes", "down"), s["down"]["lost_frames"] - prev["down"]["lost_frames"],
                    s["down"]["corrupted_frames"] - prev["down"]["corrupted_frames"],
                    s["down"]["overflow_bytes"] - prev["down"]["overflow_bytes"],
                    rate("out_bytes", "up"), s["up"]["lost_frames"] - prev["up"]["lost_frames"],
                    "  [LINK CUT]" if s["cut_active"] else ""))
                prev = s
    except KeyboardInterrupt:
        pass
    print(json.dumps(link.stats()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
