"""End-to-end tests for tools/fake_vehicle.py.

Each test starts a fresh simulator in-process (background thread) on a free TCP
port with a high --speedup and talks to it exactly like a GCS would, through
pymavlink (sysid 255, compid 190). One test also drives the real CLI as a
subprocess.

    python -m pytest tools/tests -q
"""
import math
import os
import signal
import socket
import subprocess
import sys
import time

os.environ['MAVLINK20'] = '1'

import pytest  # noqa: E402

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)

from fakevehicle import FakeVehicle, SimConfig  # noqa: E402
from fakevehicle.mav import mavlink  # noqa: E402
from pymavlink import mavutil  # noqa: E402

C = mavlink
ACCEPTED = C.MAV_RESULT_ACCEPTED
HOME = (-35.363261, 149.165230, 584.0)
STABILIZE, ALT_HOLD, AUTO, GUIDED, LOITER, RTL, LAND = 0, 2, 3, 4, 5, 6, 9


def offset(lat, lon, dn, de):
    r = 6378137.0
    return (lat + math.degrees(dn / r), lon + math.degrees(de / (r * math.cos(math.radians(lat)))))


class Gcs(object):
    """Tiny pymavlink GCS wrapper that remembers STATUSTEXTs and heartbeats."""

    def __init__(self, port, timeout=5.0):
        self.m = mavutil.mavlink_connection('tcp:127.0.0.1:%d' % port, source_system=255,
                                            source_component=190)
        self.texts = []
        self.history = []   # every message received, in order
        self.hb = None
        self.hb = self.expect('HEARTBEAT', lambda h: h.get_srcSystem() == 1, timeout)

    @property
    def mav(self):
        return self.m.mav

    def close(self):
        self.m.close()

    def recv(self, types=None, cond=None, timeout=5.0):
        if isinstance(types, str):
            types = (types,)
        deadline = time.time() + timeout
        while True:
            left = deadline - time.time()
            if left <= 0:
                return None
            msg = self.m.recv_match(blocking=True, timeout=min(left, 0.25))
            if msg is None:
                continue
            t = msg.get_type()
            self.history.append(msg)
            if t == 'STATUSTEXT':
                self.texts.append(msg.text)
            elif t == 'HEARTBEAT' and msg.get_srcSystem() == 1:
                self.hb = msg
            if types and t not in types:
                continue
            if cond and not cond(msg):
                continue
            return msg

    def expect(self, types, cond=None, timeout=5.0, what=None):
        msg = self.recv(types, cond, timeout)
        assert msg is not None, 'timeout waiting for %s' % (what or types)
        return msg

    def drain(self, seconds):
        end = time.time() + seconds
        while time.time() < end:
            self.recv(None, None, end - time.time())

    def command(self, cmd, p1=0, p2=0, p3=0, p4=0, p5=0, p6=0, p7=0, timeout=3.0):
        self.mav.command_long_send(1, 1, cmd, 0, p1, p2, p3, p4, p5, p6, p7)
        return self.expect('COMMAND_ACK', lambda a: a.command == cmd, timeout,
                           'COMMAND_ACK for %d' % cmd).result

    def command_int(self, cmd, frame=0, p1=0, p2=0, p3=0, p4=0, x=0, y=0, z=0, timeout=3.0):
        self.mav.command_int_send(1, 1, frame, cmd, 0, 0, p1, p2, p3, p4, x, y, z)
        return self.expect('COMMAND_ACK', lambda a: a.command == cmd, timeout,
                           'COMMAND_ACK for %d' % cmd).result

    def set_mode(self, mode):
        return self.command(C.MAV_CMD_DO_SET_MODE, C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, mode)

    def wait_hb(self, cond, timeout=5.0, what='heartbeat'):
        return self.expect('HEARTBEAT', lambda h: h.get_srcSystem() == 1 and cond(h), timeout, what)

    def wait_text(self, needle, timeout=5.0):
        if any(needle in t for t in self.texts):
            return
        self.expect('STATUSTEXT', lambda m: needle in m.text, timeout, 'STATUSTEXT %r' % needle)

    def wait_ready(self, timeout=10.0):
        """Home/EKF ready: REQUEST_MESSAGE(HOME_POSITION) is only accepted once home is set."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.command(C.MAV_CMD_REQUEST_MESSAGE, C.MAVLINK_MSG_ID_HOME_POSITION) == ACCEPTED:
                return self.expect('HOME_POSITION', timeout=2)
            time.sleep(0.05)
        raise AssertionError('vehicle never became ready (no home)')

    def takeoff(self, alt=10.0):
        self.wait_ready()
        assert self.set_mode(GUIDED) == ACCEPTED
        assert self.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 1) == ACCEPTED
        assert self.command(C.MAV_CMD_NAV_TAKEOFF, p7=alt) == ACCEPTED
        self.expect('GLOBAL_POSITION_INT', lambda m: m.relative_alt >= (alt - 0.5) * 1000, 20,
                    'takeoff to %.0f m' % alt)

    def upload(self, items, mission_type=0, timeout=5.0):
        """items: list of (frame, command, p1, p2, p3, p4, lat, lon, alt)."""
        self.mav.mission_count_send(1, 1, len(items), mission_type)
        while True:
            msg = self.expect(('MISSION_REQUEST_INT', 'MISSION_REQUEST', 'MISSION_ACK'), timeout=timeout)
            if msg.get_type() == 'MISSION_ACK':
                return msg.type
            fr, cmd, p1, p2, p3, p4, lat, lon, alt = items[msg.seq]
            self.mav.mission_item_int_send(1, 1, msg.seq, fr, cmd, 0, 1, p1, p2, p3, p4,
                                           int(round(lat * 1e7)), int(round(lon * 1e7)), alt,
                                           mission_type)

    def download(self, mission_type=0):
        self.mav.mission_request_list_send(1, 1, mission_type)
        count = self.expect('MISSION_COUNT').count
        out = []
        for seq in range(count):
            self.mav.mission_request_int_send(1, 1, seq, mission_type)
            out.append(self.expect('MISSION_ITEM_INT', lambda m: m.seq == seq))
        self.mav.mission_ack_send(1, 1, C.MAV_MISSION_ACCEPTED, mission_type)
        return out


@pytest.fixture
def make_sim():
    sims = []

    def make(speedup=20.0, **kw):
        kw.setdefault('seed', 7)
        cfg = SimConfig(links=['tcpin:127.0.0.1:0'], speedup=speedup, **kw)
        sim = FakeVehicle(cfg).start()
        sims.append(sim)
        return sim
    yield make
    for s in sims:
        s.stop()


@pytest.fixture
def gcs_factory(make_sim):
    conns = []

    def make(**kw):
        sim = make_sim(**kw)
        g = Gcs(sim.links[0].port)
        conns.append(g)
        return sim, g
    yield make
    for g in conns:
        g.close()


def mission_square(alt=10.0):
    lat, lon, _ = HOME
    a = offset(lat, lon, 40, 0)
    b = offset(lat, lon, 40, 40)
    rel = C.MAV_FRAME_GLOBAL_RELATIVE_ALT_INT
    return [
        (C.MAV_FRAME_GLOBAL_INT, C.MAV_CMD_NAV_WAYPOINT, 0, 0, 0, 0, lat, lon, 0),   # home placeholder
        (rel, C.MAV_CMD_NAV_TAKEOFF, 0, 0, 0, 0, 0, 0, alt),
        (rel, C.MAV_CMD_NAV_WAYPOINT, 0, 0, 0, 0, a[0], a[1], alt),
        (rel, C.MAV_CMD_NAV_WAYPOINT, 0, 0, 0, 0, b[0], b[1], alt + 5),
        (rel, C.MAV_CMD_NAV_RETURN_TO_LAUNCH, 0, 0, 0, 0, 0, 0, 0),
    ]


# ---------------------------------------------------------------- identity
def test_heartbeat_and_identity(gcs_factory):
    sim, g = gcs_factory()
    hb = g.hb
    assert hb.get_srcSystem() == 1 and hb.get_srcComponent() == 1
    assert hb.get_msgbuf()[0] == 0xFD, 'not MAVLink 2'
    assert hb.type == C.MAV_TYPE_QUADROTOR
    assert hb.autopilot == C.MAV_AUTOPILOT_ARDUPILOTMEGA
    assert hb.base_mode & C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED
    assert not hb.base_mode & C.MAV_MODE_FLAG_SAFETY_ARMED
    assert hb.custom_mode == STABILIZE
    assert hb.system_status == C.MAV_STATE_STANDBY

    assert g.command(C.MAV_CMD_REQUEST_MESSAGE, C.MAVLINK_MSG_ID_AUTOPILOT_VERSION) == ACCEPTED
    av = g.expect('AUTOPILOT_VERSION')
    assert av.flight_sw_version == 0x040507FF          # 4.5.7 official
    for cap in (C.MAV_PROTOCOL_CAPABILITY_MISSION_INT, C.MAV_PROTOCOL_CAPABILITY_PARAM_FLOAT,
                C.MAV_PROTOCOL_CAPABILITY_COMMAND_INT, C.MAV_PROTOCOL_CAPABILITY_MAVLINK2,
                C.MAV_PROTOCOL_CAPABILITY_SET_POSITION_TARGET_GLOBAL_INT,
                C.MAV_PROTOCOL_CAPABILITY_SET_POSITION_TARGET_LOCAL_NED):
        assert av.capabilities & cap
    assert not av.capabilities & C.MAV_PROTOCOL_CAPABILITY_FTP
    assert g.command(C.MAV_CMD_REQUEST_AUTOPILOT_CAPABILITIES, 1) == ACCEPTED
    g.expect('AUTOPILOT_VERSION')

    seen = set()
    end = time.time() + 1.5
    while time.time() < end:
        m = g.recv(timeout=end - time.time())
        if m:
            seen.add(m.get_type())
    for t in ('SYS_STATUS', 'GPS_RAW_INT', 'GLOBAL_POSITION_INT', 'ATTITUDE', 'VFR_HUD',
              'BATTERY_STATUS', 'VIBRATION', 'EKF_STATUS_REPORT', 'RC_CHANNELS',
              'SERVO_OUTPUT_RAW', 'MISSION_CURRENT', 'NAV_CONTROLLER_OUTPUT', 'SYSTEM_TIME'):
        assert t in seen, t
    home = g.wait_ready()
    assert abs(home.latitude / 1e7 - HOME[0]) < 1e-5 and abs(home.altitude / 1000.0 - HOME[2]) < 0.5
    gps = g.expect('GPS_RAW_INT')
    assert gps.fix_type == 3 and gps.satellites_visible == 14 and gps.eph == 80
    bat = g.expect('BATTERY_STATUS')
    assert all(3000 < v < 4300 for v in bat.voltages[:4]) and bat.voltages[4] == 65535


def test_unknown_command_is_unsupported(gcs_factory):
    sim, g = gcs_factory()
    assert g.command(C.MAV_CMD_DO_GRIPPER, 1, 1) == C.MAV_RESULT_UNSUPPORTED
    assert g.command_int(C.MAV_CMD_DO_GRIPPER, 0, 1, 1) == C.MAV_RESULT_UNSUPPORTED


def test_tcp_disconnect_and_reconnect(make_sim):
    sim = make_sim()
    port = sim.links[0].port
    g1 = Gcs(port)
    g1.close()
    time.sleep(0.2)
    g2 = Gcs(port)
    g3 = Gcs(port)            # two GCS at once
    assert g2.command(C.MAV_CMD_REQUEST_MESSAGE, 0) == ACCEPTED
    g3.expect('HEARTBEAT')
    g2.close()
    g3.close()
    time.sleep(0.2)
    g4 = Gcs(port)
    g4.close()


# -------------------------------------------------------------- parameters
def test_param_download_with_drop_and_recovery(gcs_factory):
    sim, g = gcs_factory(param_drop=0.1)
    g.mav.param_request_list_send(1, 1)
    got = {}
    count = None
    last = time.time()
    while time.time() - last < 0.7:
        m = g.recv('PARAM_VALUE', timeout=0.3)
        if m:
            got[m.param_index] = m
            count = m.param_count
            last = time.time()
    assert count and count >= 300
    missing = sorted(set(range(count)) - set(got))
    assert missing, 'expected --param-drop 0.1 to drop some PARAM_VALUEs'
    for _round in range(3):
        for idx in missing:
            g.mav.param_request_read_send(1, 1, b'', idx)
        end = time.time() + 1.0
        while time.time() < end and set(range(count)) - set(got):
            m = g.recv('PARAM_VALUE', timeout=0.2)
            if m:
                got[m.param_index] = m
        missing = sorted(set(range(count)) - set(got))
        if not missing:
            break
    assert not missing, 'still missing %d params' % len(missing)
    by_name = dict((m.param_id, m) for m in got.values())
    assert len(by_name) == count
    assert by_name['FRAME_CLASS'].param_type == C.MAV_PARAM_TYPE_INT8
    assert by_name['ATC_RAT_RLL_P'].param_type == C.MAV_PARAM_TYPE_REAL32
    assert by_name['RTL_ALT'].param_type == C.MAV_PARAM_TYPE_INT32
    assert by_name['LAND_SPEED'].param_type == C.MAV_PARAM_TYPE_INT16
    assert by_name['WPNAV_SPEED'].param_value == 500
    g.mav.param_request_read_send(1, 1, b'RTL_ALT', -1)
    m = g.expect('PARAM_VALUE', lambda p: p.param_id == 'RTL_ALT')
    assert m.param_value == 1500 and 0 <= m.param_index < count


def test_param_set_roundtrip_and_persistence(make_sim, tmp_path):
    pfile = str(tmp_path / 'params.json')
    sim = make_sim(param_file=pfile)
    g = Gcs(sim.links[0].port)
    g.mav.param_set_send(1, 1, b'RTL_ALT', 2500, C.MAV_PARAM_TYPE_INT32)
    m = g.expect('PARAM_VALUE', lambda p: p.param_id == 'RTL_ALT')
    assert m.param_value == 2500 and m.param_type == C.MAV_PARAM_TYPE_INT32
    g.mav.param_set_send(1, 1, b'ATC_RAT_RLL_P', 0.142, C.MAV_PARAM_TYPE_REAL32)
    m = g.expect('PARAM_VALUE', lambda p: p.param_id == 'ATC_RAT_RLL_P')
    assert abs(m.param_value - 0.142) < 1e-6 and m.param_type == C.MAV_PARAM_TYPE_REAL32
    g.mav.param_set_send(1, 1, b'FRAME_TYPE', 3.4, C.MAV_PARAM_TYPE_INT8)   # rounded like AP
    m = g.expect('PARAM_VALUE', lambda p: p.param_id == 'FRAME_TYPE')
    assert m.param_value == 3
    g.mav.param_request_read_send(1, 1, b'RTL_ALT', -1)
    assert g.expect('PARAM_VALUE', lambda p: p.param_id == 'RTL_ALT').param_value == 2500
    deadline = time.time() + 3
    while time.time() < deadline and not os.path.exists(pfile):
        time.sleep(0.05)
    g.close()
    sim.stop()
    sim2 = make_sim(param_file=pfile)
    assert sim2.params.get('RTL_ALT') == 2500
    assert sim2.params.get('FRAME_TYPE') == 3


# ---------------------------------------------------------------- missions
def test_mission_upload_download(gcs_factory):
    sim, g = gcs_factory()
    g.wait_ready()
    items = mission_square()
    assert g.upload(items) == C.MAV_MISSION_ACCEPTED
    down = g.download()
    assert len(down) == len(items)
    assert abs(down[0].x / 1e7 - HOME[0]) < 1e-5 and abs(down[0].y / 1e7 - HOME[1]) < 1e-5  # seq0 = home
    for it, d in zip(items[1:], down[1:]):
        fr, cmd, p1, p2, p3, p4, lat, lon, alt = it
        assert (d.frame, d.command) == (fr, cmd)
        assert (d.param1, d.param2, d.param3, d.param4) == (p1, p2, p3, p4)
        assert (d.x, d.y) == (int(round(lat * 1e7)), int(round(lon * 1e7)))
        assert abs(d.z - alt) < 1e-4
    # legacy MISSION_REQUEST is answered with MISSION_ITEM_INT too
    g.mav.mission_request_send(1, 1, 2, 0)
    assert g.expect('MISSION_ITEM_INT', lambda m: m.seq == 2).command == C.MAV_CMD_NAV_WAYPOINT

    # fence and rally are stored separately
    fence = [(C.MAV_FRAME_GLOBAL_INT, C.MAV_CMD_NAV_FENCE_CIRCLE_INCLUSION, 150, 0, 0, 0,
              HOME[0], HOME[1], 0)]
    assert g.upload(fence, mission_type=1) == C.MAV_MISSION_ACCEPTED
    assert len(g.download(1)) == 1 and len(g.download(0)) == len(items)

    # vehicle re-requests an item the GCS never sends (1.5 s timeout)
    g.mav.mission_count_send(1, 1, 2, 2)
    first = g.expect('MISSION_REQUEST_INT', lambda m: m.mission_type == 2 and m.seq == 0)
    assert first is not None
    t0 = time.time()
    g.expect('MISSION_REQUEST_INT', lambda m: m.mission_type == 2 and m.seq == 0, timeout=3)
    assert 1.0 < time.time() - t0 < 3.0
    g.mav.mission_clear_all_send(1, 1, 2)
    g.expect('MISSION_ACK', lambda a: a.mission_type == 2)

    g.mav.mission_clear_all_send(1, 1, 0)
    assert g.expect('MISSION_ACK', lambda a: a.mission_type == 0).type == C.MAV_MISSION_ACCEPTED
    g.mav.mission_request_list_send(1, 1, 0)
    assert g.expect('MISSION_COUNT').count == 1      # only home remains


# ------------------------------------------------------------------ flight
def test_guided_arm_takeoff(gcs_factory):
    sim, g = gcs_factory(speedup=40)
    g.wait_ready()
    assert g.set_mode(GUIDED) == ACCEPTED
    assert g.command(C.MAV_CMD_NAV_TAKEOFF, p7=10) == C.MAV_RESULT_FAILED   # not armed yet
    # (take off right away: DISARM_DELAY=10 s of *sim* time is only 0.25 s wall at 40x)
    assert g.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 1) == ACCEPTED
    assert g.command(C.MAV_CMD_NAV_TAKEOFF, p7=12) == ACCEPTED
    g.wait_text('Arming motors')
    hb = g.wait_hb(lambda h: h.base_mode & C.MAV_MODE_FLAG_SAFETY_ARMED)
    assert hb.system_status == C.MAV_STATE_ACTIVE and hb.custom_mode == GUIDED
    pos = g.expect('GLOBAL_POSITION_INT', lambda m: m.relative_alt >= 11500, 15, 'reach 12 m')
    assert abs(pos.lat / 1e7 - HOME[0]) < 2e-5
    vfr = g.expect('VFR_HUD', lambda m: abs(m.climb) < 0.2, 10)
    assert 25 <= vfr.throttle <= 50          # ~hover throttle 0.35
    assert g.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 0) == C.MAV_RESULT_FAILED  # flying
    ess = g.expect('EXTENDED_SYS_STATE')
    assert ess.landed_state == C.MAV_LANDED_STATE_IN_AIR

    # GUIDED body-frame velocity + yaw rate (SET_POSITION_TARGET_LOCAL_NED)
    mask = 0b0000010111000111   # ignore pos, accel and yaw -> velocity + yaw_rate
    g.mav.set_position_target_local_ned_send(0, 1, 1, C.MAV_FRAME_BODY_NED, mask,
                                             0, 0, 0, 4.0, 0, 0, 0, 0, 0, 0, 0.3)
    g.expect('VFR_HUD', lambda m: m.groundspeed > 3.0, 5, 'body velocity')


def test_mode_changes(gcs_factory):
    sim, g = gcs_factory()
    g.wait_ready()
    assert g.set_mode(LOITER) == ACCEPTED
    g.wait_hb(lambda h: h.custom_mode == LOITER, what='LOITER heartbeat')
    g.wait_text('Mode LOITER')
    # SET_MODE message: ArduPilot acks it with COMMAND_ACK.command == 11
    g.mav.set_mode_send(1, C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, ALT_HOLD)
    ack = g.expect('COMMAND_ACK', lambda a: a.command == C.MAVLINK_MSG_ID_SET_MODE)
    assert ack.result == ACCEPTED
    g.wait_hb(lambda h: h.custom_mode == ALT_HOLD, what='ALT_HOLD heartbeat')
    assert g.set_mode(12) == C.MAV_RESULT_FAILED            # not a copter mode
    assert g.set_mode(AUTO) == C.MAV_RESULT_FAILED          # no mission loaded
    for mode in (RTL, STABILIZE, 21, 16, 17):
        assert g.set_mode(mode) == ACCEPTED
    # arming refused in LAND unless forced (param2 = 21196)
    assert g.set_mode(LAND) == ACCEPTED
    assert g.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 1) == C.MAV_RESULT_DENIED
    g.wait_text('PreArm: Mode not armable')
    assert g.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 1, 21196) == ACCEPTED
    g.wait_text('Arming motors')


def test_auto_mission_progresses(gcs_factory):
    sim, g = gcs_factory(speedup=40)
    g.wait_ready()
    assert g.upload(mission_square()) == C.MAV_MISSION_ACCEPTED
    assert g.set_mode(GUIDED) == ACCEPTED
    assert g.command(C.MAV_CMD_COMPONENT_ARM_DISARM, 1) == ACCEPTED
    start = len(g.history)
    assert g.command(C.MAV_CMD_MISSION_START) == ACCEPTED
    g.expect('MISSION_ITEM_REACHED', lambda m: m.seq == 3, 20, 'MISSION_ITEM_REACHED 3')
    seen = g.history[start:]
    reached = [m.seq for m in seen if m.get_type() == 'MISSION_ITEM_REACHED']
    currents = set(m.seq for m in seen if m.get_type() == 'MISSION_CURRENT')
    assert reached == [1, 2, 3], reached
    assert {1, 2, 3} <= currents, currents
    assert any(m.get_type() == 'HEARTBEAT' and m.custom_mode == AUTO for m in seen)
    g.wait_text('Mission: 1 TakeOff')
    g.wait_text('Mission: 2 WP')
    g.wait_text('Reached command #2')
    # mission ends with RTL: lands and disarms, item 4 (RTL) reported reached
    g.expect('MISSION_ITEM_REACHED', lambda m: m.seq == 4, 30, 'MISSION_ITEM_REACHED 4')
    g.wait_hb(lambda h: not h.base_mode & C.MAV_MODE_FLAG_SAFETY_ARMED, 5, 'disarm after RTL')
    g.wait_text('Mission complete')


def test_rtl_lands_and_disarms(gcs_factory):
    sim, g = gcs_factory(speedup=40)
    g.takeoff(15)
    tgt = offset(HOME[0], HOME[1], 0, 60)
    res = g.command_int(C.MAV_CMD_DO_REPOSITION, C.MAV_FRAME_GLOBAL_RELATIVE_ALT_INT, -1,
                        C.MAV_DO_REPOSITION_FLAGS_CHANGE_MODE, 0, float('nan'),
                        int(tgt[0] * 1e7), int(tgt[1] * 1e7), 20)
    assert res == ACCEPTED
    g.expect('GLOBAL_POSITION_INT', lambda m: abs(m.lon / 1e7 - tgt[1]) < 3e-5 and m.relative_alt > 19000,
             20, 'reposition 60 m east')
    assert g.command(C.MAV_CMD_NAV_RETURN_TO_LAUNCH) == ACCEPTED
    g.wait_hb(lambda h: h.custom_mode == RTL, what='RTL heartbeat')
    g.wait_hb(lambda h: not h.base_mode & C.MAV_MODE_FLAG_SAFETY_ARMED, 30, 'disarm after RTL')
    g.wait_text('Disarming motors')
    pos = g.expect('GLOBAL_POSITION_INT')
    assert pos.relative_alt < 300
    assert abs(pos.lat / 1e7 - HOME[0]) < 3e-5 and abs(pos.lon / 1e7 - HOME[1]) < 3e-5


def test_battery_failsafe_triggers_rtl(gcs_factory):
    sim, g = gcs_factory(speedup=40, battery_pct=18)
    g.takeoff(10)
    g.wait_text('Battery 1 is low', 15)
    g.wait_hb(lambda h: h.custom_mode == RTL, 5, 'RTL after battery failsafe')


# ------------------------------------------------------------- calibration
def test_accel_cal_six_position(gcs_factory):
    sim, g = gcs_factory()
    assert g.command(C.MAV_CMD_PREFLIGHT_CALIBRATION, 0, 0, 0, 0, 1) == ACCEPTED
    for pos in range(1, 7):
        g.expect('COMMAND_LONG', lambda m: m.command == C.MAV_CMD_ACCELCAL_VEHICLE_POS and m.param1 == pos,
                 5, 'ACCELCAL_VEHICLE_POS %d' % pos)
        g.wait_text('Place vehicle')
        assert g.command(C.MAV_CMD_ACCELCAL_VEHICLE_POS, pos) == ACCEPTED
    g.expect('COMMAND_LONG', lambda m: m.command == C.MAV_CMD_ACCELCAL_VEHICLE_POS and
             m.param1 == C.ACCELCAL_VEHICLE_POS_SUCCESS, 5, 'ACCELCAL SUCCESS')
    g.wait_text('Calibration successful')
    for t in ('level', 'LEFT', 'RIGHT', 'nose DOWN', 'nose UP', 'BACK'):
        assert any(t in x for x in g.texts if x.startswith('Place vehicle')), t
    # simple cals
    assert g.command(C.MAV_CMD_PREFLIGHT_CALIBRATION, 1) == ACCEPTED      # gyro
    assert g.command(C.MAV_CMD_PREFLIGHT_CALIBRATION, 0, 0, 1) == ACCEPTED  # baro
    assert g.command(C.MAV_CMD_PREFLIGHT_CALIBRATION, 0, 0, 0, 0, 2) == ACCEPTED  # level
    g.wait_text('Trim OK')
    assert g.command(C.MAV_CMD_PREFLIGHT_CALIBRATION, 0, 0, 0, 0, 4) == ACCEPTED  # simple accel


def test_mag_cal_progress_and_report(gcs_factory):
    sim, g = gcs_factory()
    assert g.command(C.MAV_CMD_DO_START_MAG_CAL, 0, 0, 1) == ACCEPTED   # autosave
    pcts = []
    report = None
    deadline = time.time() + 10
    while time.time() < deadline and report is None:
        m = g.recv(('MAG_CAL_PROGRESS', 'MAG_CAL_REPORT'), timeout=deadline - time.time())
        if m is None:
            break
        if m.get_type() == 'MAG_CAL_PROGRESS':
            assert m.compass_id == 0
            pcts.append(m.completion_pct)
        else:
            report = m
    assert report is not None, 'no MAG_CAL_REPORT'
    assert len(pcts) >= 2 and pcts == sorted(pcts) and pcts[-1] > pcts[0]
    assert report.cal_status == C.MAG_CAL_SUCCESS and report.autosaved == 1
    assert 0 < report.fitness < 16
    # without autosave the GCS must accept; cancel always acks
    assert g.command(C.MAV_CMD_DO_START_MAG_CAL, 0, 0, 0) == ACCEPTED
    rep = g.expect('MAG_CAL_REPORT', lambda r: r.autosaved == 0, 10)
    assert rep.cal_status == C.MAG_CAL_SUCCESS
    assert g.command(C.MAV_CMD_DO_ACCEPT_MAG_CAL) == ACCEPTED
    assert g.command(C.MAV_CMD_DO_CANCEL_MAG_CAL) == ACCEPTED


# -------------------------------------------------------------------- logs
def test_log_list_and_download(gcs_factory, tmp_path):
    sim, g = gcs_factory()
    g.mav.log_request_list_send(1, 1, 0, 0xFFFF)
    entries = {}
    while len(entries) < 3:
        e = g.expect('LOG_ENTRY', timeout=5)
        entries[e.id] = e
    assert sorted(entries) == [1, 2, 3]
    assert all(e.num_logs == 3 and e.last_log_num == 3 for e in entries.values())
    assert all(50 * 1024 <= e.size <= 210 * 1024 and e.time_utc > 1.6e9 for e in entries.values())
    size = entries[1].size
    g.mav.log_request_data_send(1, 1, 1, 0, 0xFFFFFFFF)
    chunks = {}
    deadline = time.time() + 20
    total = 0
    while total < size and time.time() < deadline:
        d = g.recv('LOG_DATA', lambda m: m.id == 1, timeout=deadline - time.time())
        if d is None:
            break
        assert d.count <= 90
        if d.ofs not in chunks:
            chunks[d.ofs] = bytes(d.data[:d.count])
            total += d.count
    g.mav.log_request_end_send(1, 1)
    assert total == size, '%d of %d bytes' % (total, size)
    data = b''.join(chunks[o] for o in sorted(chunks))
    ofs = 0
    for o in sorted(chunks):
        assert o == ofs
        ofs += len(chunks[o])
    assert len(data) == size and data[:2] == b'\xa3\x95'
    # partial request (what a GCS does to re-fetch a missing bin)
    g.mav.log_request_data_send(1, 1, 2, 900, 180)
    parts = [g.expect('LOG_DATA', lambda m: m.id == 2) for _ in range(2)]
    assert [(p.ofs, p.count) for p in parts] == [(900, 90), (990, 90)]
    # the downloaded bytes are a real DataFlash log
    path = str(tmp_path / 'log1.bin')
    with open(path, 'wb') as f:
        f.write(data)
    df = mavutil.mavlink_connection(path)
    types = set()
    gps = None
    while True:
        m = df.recv_match()
        if m is None:
            break
        types.add(m.get_type())
        if m.get_type() == 'GPS' and gps is None:
            gps = m
    assert {'PARM', 'MSG', 'ATT', 'GPS', 'BAT'} <= types
    assert abs(gps.Lat - HOME[0]) < 0.01


# ------------------------------------------------------- streams / reboot
def test_stream_rate_control(gcs_factory):
    sim, g = gcs_factory()
    assert g.command(C.MAV_CMD_SET_MESSAGE_INTERVAL, C.MAVLINK_MSG_ID_ATTITUDE, 500000) == ACCEPTED
    g.mav.request_data_stream_send(1, 1, C.MAV_DATA_STREAM_POSITION, 0, 0)
    g.drain(0.3)
    counts = {}
    end = time.time() + 2.0
    while time.time() < end:
        m = g.recv(timeout=end - time.time())
        if m:
            counts[m.get_type()] = counts.get(m.get_type(), 0) + 1
    assert 2 <= counts.get('ATTITUDE', 0) <= 6, counts.get('ATTITUDE')
    assert counts.get('GLOBAL_POSITION_INT', 0) == 0
    assert counts.get('HEARTBEAT', 0) >= 1


def test_reboot_goes_silent_and_comes_back(gcs_factory):
    sim, g = gcs_factory()
    assert g.command(C.MAV_CMD_PREFLIGHT_REBOOT_SHUTDOWN, 1) == ACCEPTED
    g.drain(0.1)
    t0 = time.time()
    assert g.recv(timeout=2.0) is None, 'vehicle should be silent while rebooting'
    hb = g.expect('HEARTBEAT', timeout=5)
    assert 2.0 < time.time() - t0 + 0.1 < 6.0
    assert hb.system_status == C.MAV_STATE_STANDBY
    g.wait_text('ArduCopter V4.5.7', 3)


# ----------------------------------------------------------------- CLI
def _free_port():
    s = socket.socket()
    s.bind(('127.0.0.1', 0))
    port = s.getsockname()[1]
    s.close()
    return port


def test_cli_subprocess_and_clean_shutdown():
    port = _free_port()
    script = os.path.join(TOOLS, 'fake_vehicle.py')
    kw = {}
    if sys.platform == 'win32':
        kw['creationflags'] = subprocess.CREATE_NEW_PROCESS_GROUP
    env = dict(os.environ, PYTHONUNBUFFERED='1')
    proc = subprocess.Popen([sys.executable, script, '--link', 'tcpin:127.0.0.1:%d' % port,
                             '--param-file', 'none', '--speedup', '5', '--rtk'],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env, **kw)
    try:
        deadline = time.time() + 15
        while True:
            try:
                socket.create_connection(('127.0.0.1', port), timeout=0.5).close()
                break
            except OSError:
                assert proc.poll() is None, proc.stdout.read().decode(errors='replace')
                assert time.time() < deadline, 'CLI did not start listening'
                time.sleep(0.2)
        g = Gcs(port, timeout=10)
        assert g.hb.autopilot == C.MAV_AUTOPILOT_ARDUPILOTMEGA
        gps = g.expect('GPS_RAW_INT')
        assert gps.fix_type == 6 and gps.eph == 10        # --rtk
        g.close()
        if sys.platform == 'win32':
            proc.send_signal(signal.CTRL_BREAK_EVENT)
        else:
            proc.send_signal(signal.SIGINT)
        out, _ = proc.communicate(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.communicate()
    text = out.decode(errors='replace')
    assert proc.returncode == 0, text
    assert 'fake ArduCopter up' in text and 'TCP client connected' in text
    assert 'fake vehicle stopped' in text
