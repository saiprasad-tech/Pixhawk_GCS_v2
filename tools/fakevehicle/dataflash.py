"""Minimal ArduPilot DataFlash (.bin) writer and the on-board log store.

The produced bytes are a valid DataFlash stream (FMT-described records with the
0xA3 0x95 header), so downloaded logs open in Mission Planner / MAVExplorer /
pymavlink's DFReader. Three synthetic logs exist at boot; every armed flight
is recorded as a new log when the vehicle disarms.
"""
import math
import random
import struct
import time

HEAD = b'\xa3\x95'

_STRUCT = {'b': 'b', 'B': 'B', 'h': 'h', 'H': 'H', 'i': 'i', 'I': 'I', 'f': 'f',
           'd': 'd', 'n': '4s', 'N': '16s', 'Z': '64s', 'c': 'h', 'C': 'H',
           'e': 'i', 'E': 'I', 'L': 'i', 'M': 'B', 'q': 'q', 'Q': 'Q'}

# name: (type id, format, columns)
FORMATS = [
    ('FMT', 128, 'BBnNZ', 'Type,Length,Name,Format,Columns'),
    ('PARM', 64, 'QNf', 'TimeUS,Name,Value'),
    ('MSG', 65, 'QZ', 'TimeUS,Message'),
    ('MODE', 66, 'QMBB', 'TimeUS,Mode,ModeNum,Rsn'),
    ('EV', 67, 'QB', 'TimeUS,Id'),
    ('ATT', 68, 'QccccCCCC', 'TimeUS,DesRoll,Roll,DesPitch,Pitch,DesYaw,Yaw,ErrRP,ErrYaw'),
    ('CTUN', 69, 'Qffffffff', 'TimeUS,ThI,ABst,ThO,ThH,DAlt,Alt,BAlt,CRt'),
    ('GPS', 70, 'QBIHBcLLeffffB', 'TimeUS,Status,GMS,GWk,NSats,HDop,Lat,Lng,Alt,Spd,GCrs,VZ,Yaw,U'),
    ('POS', 71, 'QLLfff', 'TimeUS,Lat,Lng,Alt,RelHomeAlt,RelOriginAlt'),
    ('BAT', 72, 'QBfffffcfB', 'TimeUS,Inst,Volt,VoltR,Curr,CurrTot,EnrgTot,Temp,Res,RemPct'),
    ('VIBE', 73, 'QBfffI', 'TimeUS,IMU,VibeX,VibeY,VibeZ,Clip'),
]

EV_ARMED, EV_DISARMED = 10, 11
GPS_EPOCH_UNIX = 315964800
GPS_LEAP = 18


def gps_week_ms(unix_t):
    t = unix_t - GPS_EPOCH_UNIX + GPS_LEAP
    return int(t // 604800), int((t % 604800) * 1000)


class DataflashWriter(object):
    def __init__(self):
        self.buf = bytearray()
        self.fmts = {}
        for name, tid, fmt, cols in FORMATS:
            st = struct.Struct('<' + ''.join(_STRUCT[c] for c in fmt))
            self.fmts[name] = (tid, st)
        for name, tid, fmt, cols in FORMATS:
            st = self.fmts[name][1]
            self.write('FMT', tid, st.size + 3, name.encode(), fmt.encode(), cols.encode())

    def write(self, name, *values):
        tid, st = self.fmts[name]
        vals = [v.encode() if isinstance(v, str) else v for v in values]
        self.buf += HEAD + bytes([tid]) + st.pack(*vals)

    def __len__(self):
        return len(self.buf)


class LogFile(object):
    def __init__(self, log_id, time_utc, data=None, generator=None):
        self.id = log_id
        self.time_utc = int(time_utc)
        self._data = data
        self._gen = generator
        self._size = len(data) if data is not None else None

    @property
    def data(self):
        if self._data is None:
            self._data = bytes(self._gen())
            self._gen = None
        return self._data

    @property
    def size(self):
        if self._size is None:
            self._size = len(self.data)
        return self._size


def _cd(rad):
    return int(round(math.degrees(rad) * 100))


def synthetic_log(target_size, home, params, seed, start_unix):
    """Build a plausible ~target_size byte flight log: takeoff, circle, land."""
    rng = random.Random(seed)
    lat0, lon0, alt0 = home
    w = DataflashWriter()
    for msg in ('ArduCopter V4.5.7 (2a3dc4b7)', 'ChibiOS: 6a85082c',
                'CubeOrange 003A002B 3137510A 39313635', 'Frame: QUAD/X'):
        w.write('MSG', 0, msg)
    for name in params.names:
        w.write('PARM', 0, name, params.values[name])
    w.write('MODE', 1000, 4, 4, 2)
    w.write('EV', 1500000, EV_ARMED)
    dt = 0.1
    t = 2.0
    radius = 40.0 + rng.random() * 40.0
    cruise_alt = 20.0 + rng.random() * 20.0
    speed = 5.0
    bytes_per_s = 1150.0
    total = max(60.0, (target_size - len(w)) / bytes_per_s)
    yaw = rng.random() * 2 * math.pi
    soc_used = 0.0
    step = 0
    alt = 0.0
    while len(w) < target_size:
        phase_t = t - 2.0
        if phase_t < cruise_alt / 2.5:
            alt, climb, n, e = 2.5 * phase_t, 2.5, 0.0, 0.0
            hspeed = 0.0
        elif t < total - 20:
            alt, climb = cruise_alt, 0.0
            ang = (phase_t - cruise_alt / 2.5) * speed / radius
            n = radius * math.sin(ang)
            e = radius * (1 - math.cos(ang))
            yaw = ang + math.pi / 2
            hspeed = speed
        else:
            climb = -1.5 if alt > 1.0 else -0.5
            alt = max(0.0, alt + climb * dt)
            hspeed = 0.0
        lat = lat0 + math.degrees(n / 6378137.0)
        lon = lon0 + math.degrees(e / (6378137.0 * math.cos(math.radians(lat0))))
        tus = int(t * 1e6)
        roll = math.atan2(speed * speed / radius, 9.81) if hspeed else 0.0
        roll += rng.gauss(0, 0.01)
        pitch = (-0.08 if hspeed else 0.0) + rng.gauss(0, 0.01)
        thr = 0.35 + 0.05 * climb + rng.gauss(0, 0.01)
        w.write('ATT', tus, _cd(roll), _cd(roll), _cd(pitch), _cd(pitch),
                _cd(yaw) % 36000, _cd(yaw) % 36000, 2, 5)
        w.write('CTUN', tus, thr, 0.0, thr, 0.35, alt, alt + rng.gauss(0, 0.05),
                alt + rng.gauss(0, 0.2), climb)
        if step % 2 == 0:
            wk, ms = gps_week_ms(start_unix + t)
            w.write('GPS', tus, 3, ms, wk, 14, 80, int(lat * 1e7), int(lon * 1e7),
                    int((alt0 + alt) * 100), hspeed, math.degrees(yaw) % 360, -climb, 0.0, 1)
            w.write('POS', tus, int(lat * 1e7), int(lon * 1e7), alt0 + alt, alt, alt)
        if step % 10 == 0:
            curr = 14.0 if alt > 0.2 else 0.8
            soc_used += curr * 1.0 / 3.6
            volt = 16.6 - 1.4 * (soc_used / 5000.0) - curr * 0.02
            w.write('BAT', tus, 0, volt, volt + curr * 0.02, curr, soc_used, soc_used * volt / 1000.0,
                    3150, 0.02, max(0, int(100 - soc_used / 50.0)))
            w.write('VIBE', tus, 0, 6 + rng.random() * 6, 6 + rng.random() * 6,
                    10 + rng.random() * 5, 0)
        t += dt
        step += 1
    w.write('EV', int(t * 1e6), EV_DISARMED)
    return bytes(w.buf)


class FlightRecorder(object):
    """Records the live simulated flight while armed."""

    def __init__(self, vehicle):
        self.v = vehicle
        self.w = DataflashWriter()
        self.next_sample = 0.0
        self.step = 0
        self.start_unix = time.time()
        p = vehicle.params
        for msg in vehicle.banner_lines():
            self.w.write('MSG', self.tus(), msg)
        for name in p.names:
            self.w.write('PARM', self.tus(), name, p.values[name])
        f = vehicle.flight
        self.w.write('MODE', self.tus(), f.mode, f.mode, 2)
        self.w.write('EV', self.tus(), EV_ARMED)

    def tus(self):
        return int(self.v.sim_time * 1e6)

    def text(self, s):
        self.w.write('MSG', self.tus(), s[:64])

    def mode(self, m):
        self.w.write('MODE', self.tus(), m, m, 2)

    def sample(self):
        v = self.v
        if v.sim_time < self.next_sample:
            return
        self.next_sample = v.sim_time + 0.1
        f = v.flight
        tus = self.tus()
        yaw_cd = _cd(f.yaw) % 36000
        self.w.write('ATT', tus, _cd(f.des_roll), _cd(f.roll), _cd(f.des_pitch), _cd(f.pitch),
                     yaw_cd, yaw_cd, 3, 6)
        alt = f.rel_alt()
        self.w.write('CTUN', tus, f.throttle, 0.0, f.throttle, v.params.get('MOT_THST_HOVER'),
                     f.nav_target[2] if f.nav_target else alt, alt, alt, f.vu)
        if self.step % 2 == 0:
            lat, lon, amsl = f.position()
            wk, ms = gps_week_ms(time.time())
            gs = math.hypot(f.vn, f.ve)
            self.w.write('GPS', tus, v.gps_fix_type(), ms, wk, 14, v.gps_eph(), int(lat * 1e7),
                         int(lon * 1e7), int(amsl * 100), gs,
                         math.degrees(math.atan2(f.ve, f.vn)) % 360, -f.vu, 0.0, 1)
            self.w.write('POS', tus, int(lat * 1e7), int(lon * 1e7), amsl, alt, f.u)
        if self.step % 10 == 0:
            b = v.battery
            self.w.write('BAT', tus, 0, b.voltage, b.resting_voltage(), b.current, b.consumed_mah,
                         b.consumed_wh, 3150, 0.025, b.remaining_pct())
            vx, vy, vz = v.vibration_levels()
            self.w.write('VIBE', tus, 0, vx, vy, vz, 0)
        self.step += 1

    def finish(self):
        self.w.write('EV', self.tus(), EV_DISARMED)
        return bytes(self.w.buf)


class LogStore(object):
    def __init__(self, vehicle, seed=None):
        self.v = vehicle
        self.logs = []
        now = time.time()
        home = vehicle.cfg.home[:3]
        for i, size in enumerate((52 * 1024, 118 * 1024, 196 * 1024)):
            lid = i + 1
            start = now - (4 - lid) * 86400 - 3600
            self.logs.append(LogFile(
                lid, start,
                generator=(lambda s=size, l=lid, st=start:
                           synthetic_log(s, home, vehicle.params, (seed or 0) * 100 + l, st))))
        self.recorder = None

    def get(self, log_id):
        for lf in self.logs:
            if lf.id == log_id:
                return lf
        return None

    def erase(self):
        self.logs = []

    def last_id(self):
        return self.logs[-1].id if self.logs else 0

    def start_recording(self):
        self.recorder = FlightRecorder(self.v)

    def stop_recording(self):
        if self.recorder is None:
            return None
        data = self.recorder.finish()
        lf = LogFile(self.last_id() + 1, self.recorder.start_unix, data=data)
        self.logs.append(lf)
        self.recorder = None
        return lf
