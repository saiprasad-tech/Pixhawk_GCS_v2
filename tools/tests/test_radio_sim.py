"""Checks that radio_sim.py models a link the way its profiles claim."""
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
os.environ.setdefault("MAVLINK20", "1")

import radio_sim  # noqa: E402


class Sink:
    """Stands in for an Endpoint: records what the link delivers."""

    def __init__(self):
        self.data = bytearray()

    def write(self, b: bytes):
        self.data += b


def make(profile, seed=1):
    v, g = Sink(), Sink()
    return radio_sim.RadioLink(v, g, profile, seed, quiet=True), v, g


def run(link, seconds, feed=None):
    end = time.time() + seconds
    last = time.time()
    while time.time() < end:
        if feed:
            feed()
        time.sleep(0.004)
        now = time.time()
        link.tick(now - last)
        last = now


def test_perfect_profile_is_a_transparent_pipe():
    link, v, g = make("perfect")
    payload = bytes(range(256)) * 40
    link.feed(link.down, payload)
    link.feed(link.up, b"hello")
    run(link, 0.1)
    assert bytes(g.data) == payload
    assert bytes(v.data) == b"hello"


def test_sik_throughput_is_about_57600_baud():
    link, _, g = make("sik")
    link.p.update(loss=0.0, ber=0.0)

    def feed():  # keep the radio's buffer topped up, like a busy autopilot
        if len(link.down.fifo) < 1024:
            link.feed(link.down, b"\x55" * 512)

    run(link, 0.5, feed)  # settle
    start = len(g.data)
    run(link, 2.0, feed)
    rate = (len(g.data) - start) / 2.0
    assert 4500 < rate < 6500, rate


def test_buffer_overflow_drops_bytes():
    link, _, _ = make("sik")
    link.feed(link.down, b"x" * 10_000)
    assert len(link.down.fifo) == link.p["buffer"]
    assert link.down.c["overflow_bytes"] == 10_000 - link.p["buffer"]


def test_burst_loss_matches_profile():
    link, _, _ = make("sik-range", seed=7)
    d = link.down
    n, lost, bursts, prev = 200_000, 0, 0, False
    for _ in range(n):
        x = link._lost(d)
        lost += x
        bursts += x and not prev
        prev = x
    rate = lost / n
    assert abs(rate - link.p["loss"]) < 0.01, rate
    assert abs(lost / bursts - link.p["burst"]) < 0.8, lost / bursts  # mean burst length


def test_bit_errors_are_injected_at_range():
    link, _, _ = make("sik-range", seed=3)
    frames = [bytes(252) for _ in range(2000)]
    corrupted = sum(link._corrupt(f) != f for f in frames)
    expected = 1 - (1 - link.p["ber"]) ** (252 * 8)  # ~11 % of frames
    assert abs(corrupted / len(frames) - expected) < 0.04


def test_cut_silences_both_directions():
    link, v, g = make("perfect")
    link.cut_until = time.time() + 0.3
    link.feed(link.down, b"lost")
    link.feed(link.up, b"lost")
    run(link, 0.1)
    assert not g.data and not v.data
    run(link, 0.3)
    link.feed(link.down, b"back")
    run(link, 0.1)
    assert bytes(g.data) == b"back"


def test_radio_status_reports_the_downlink_buffer_to_the_vehicle():
    from pymavlink.dialects.v20 import ardupilotmega as mavlink

    link, v, g = make("sik")
    link.feed(link.down, b"z" * 1024)  # half of the 2 KB buffer waiting to go to the GCS
    link.radio_status()
    parse = mavlink.MAVLink(None)
    to_vehicle = parse.parse_buffer(bytes(v.data))[0]
    to_gcs = parse.parse_buffer(bytes(g.data))[0]
    assert to_vehicle.get_type() == "RADIO_STATUS" and to_vehicle.get_srcSystem() == 51
    assert 45 <= to_vehicle.txbuf <= 55  # the air radio's own transmit buffer
    assert to_gcs.txbuf == 100           # the ground radio has nothing queued


def test_sik_frames_whole_packets_and_status_never_splits_one():
    """SiK MAVLINK=1: no loss and no bit errors means every packet arrives intact, even with
    RADIO_STATUS injected between them."""
    from pymavlink.dialects.v20 import ardupilotmega as mavlink

    link, _, g = make("sik")
    link.p.update(loss=0.0, ber=0.0)
    src = mavlink.MAVLink(None, srcSystem=1, srcComponent=1)
    sent = 0

    def feed():
        nonlocal sent
        if len(link.down.fifo) < 1500:
            for _ in range(5):
                link.feed(link.down, src.attitude_encode(sent, 0.1, 0.2, 0.3, 0, 0, 0).pack(src))
                src.seq = (src.seq + 1) % 256
                sent += 1

    end = time.time() + 2.5
    last_status = 0.0
    while time.time() < end:
        feed()
        if time.time() - last_status > 0.3:
            link.radio_status()
            last_status = time.time()
        run(link, 0.01)
    run(link, 0.3)
    parser = mavlink.MAVLink(None)
    msgs = parser.parse_buffer(bytes(g.data)) or []
    att = [m for m in msgs if m.get_type() == "ATTITUDE"]
    status = [m for m in msgs if m.get_type() == "RADIO_STATUS"]
    assert parser.total_receive_errors == 0
    assert len(att) > 200 and len(att) >= sent - 10  # the last few may still be in the air
    assert [m.time_boot_ms for m in att] == list(range(len(att)))  # in order, nothing split or dropped
    assert len(status) >= 7
