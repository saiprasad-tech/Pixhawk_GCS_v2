"""The fake ArduCopter: event loop, MAVLink protocol handling and telemetry."""
import collections
import logging
import math
import random
import select
import threading
import time

from .mav import (mavlink, SYSID, COMPID, SEV_CRITICAL, SEV_INFO, SEV_NOTICE, SEV_WARNING,
                  SEVERITY_NAMES, cmd_name, result_name)
from . import flight as F
from .flight import FlightModel, Battery, mode_name, MODE_NAMES
from .links import Endpoint, create_link
from .missions import MissionManager
from .params import ParamStore
from .dataflash import LogStore

log = logging.getLogger('fakevehicle')
C = mavlink

TICK = 0.02                 # 50 Hz main loop (wall clock)
SIM_STEP = 0.02             # max physics sub-step (sim seconds)
EKF_READY_S = 3.0           # sim seconds after boot until EKF/home are ready
PARAMS_PER_TICK = 12        # ~600 PARAM_VALUE/s while streaming a list
LOG_CHUNKS_PER_TICK = 40    # ~180 kB/s of LOG_DATA payload
REBOOT_SILENCE = 3.0
ACCELCAL_PROMPT_REPEAT = 2.0

FW_VERSION = (4, 5, 7)
FW_HASH = '2a3dc4b7'
OS_HASH = '6a85082c'
BOARD_NAME = 'CubeOrange'
BOARD_ID = 140

ACCEL_POS_TEXT = {1: 'level', 2: 'on its LEFT side', 3: 'on its RIGHT side',
                  4: 'nose DOWN', 5: 'nose UP', 6: 'on its BACK'}
ACCELCAL_SUCCESS = C.ACCELCAL_VEHICLE_POS_SUCCESS   # 16777215
ACCELCAL_FAILED = C.ACCELCAL_VEHICLE_POS_FAILED     # 16777216

MAV_RESULT_ACCEPTED = C.MAV_RESULT_ACCEPTED
MAV_RESULT_DENIED = C.MAV_RESULT_DENIED
MAV_RESULT_FAILED = C.MAV_RESULT_FAILED
MAV_RESULT_UNSUPPORTED = C.MAV_RESULT_UNSUPPORTED

# name, msg id, default rate (Hz), REQUEST_DATA_STREAM group (ArduPilot SRx_ mapping)
STREAMS = [
    ('HEARTBEAT', 0, 1.0, None),
    ('SYS_STATUS', 1, 2.0, 2),
    ('POWER_STATUS', 125, 1.0, 2),
    ('MEMINFO', 152, 1.0, 2),
    ('MISSION_CURRENT', 42, 1.0, 2),
    ('GPS_RAW_INT', 24, 5.0, 2),
    ('NAV_CONTROLLER_OUTPUT', 62, 2.0, 2),
    ('EXTENDED_SYS_STATE', 245, 1.0, 2),
    ('RC_CHANNELS', 65, 5.0, 3),
    ('SERVO_OUTPUT_RAW', 36, 2.0, 3),
    ('RAW_IMU', 27, 2.0, 1),
    ('SCALED_PRESSURE', 29, 2.0, 1),
    ('GLOBAL_POSITION_INT', 33, 10.0, 6),
    ('ATTITUDE', 30, 10.0, 10),
    ('VFR_HUD', 74, 5.0, 11),
    ('SYSTEM_TIME', 2, 1.0, 12),
    ('BATTERY_STATUS', 147, 1.0, 12),
    ('VIBRATION', 241, 2.0, 12),
    ('EKF_STATUS_REPORT', 193, 1.0, 12),
    ('HOME_POSITION', 242, 0.2, None),
]
STREAM_BY_ID = dict((s[1], s) for s in STREAMS)

SENSORS_PRESENT = (C.MAV_SYS_STATUS_SENSOR_3D_GYRO | C.MAV_SYS_STATUS_SENSOR_3D_ACCEL |
                   C.MAV_SYS_STATUS_SENSOR_3D_MAG | C.MAV_SYS_STATUS_SENSOR_ABSOLUTE_PRESSURE |
                   C.MAV_SYS_STATUS_SENSOR_GPS | C.MAV_SYS_STATUS_SENSOR_ANGULAR_RATE_CONTROL |
                   C.MAV_SYS_STATUS_SENSOR_ATTITUDE_STABILIZATION | C.MAV_SYS_STATUS_SENSOR_YAW_POSITION |
                   C.MAV_SYS_STATUS_SENSOR_Z_ALTITUDE_CONTROL | C.MAV_SYS_STATUS_SENSOR_XY_POSITION_CONTROL |
                   C.MAV_SYS_STATUS_SENSOR_MOTOR_OUTPUTS | C.MAV_SYS_STATUS_SENSOR_RC_RECEIVER |
                   C.MAV_SYS_STATUS_AHRS | C.MAV_SYS_STATUS_SENSOR_BATTERY | C.MAV_SYS_STATUS_LOGGING |
                   C.MAV_SYS_STATUS_PREARM_CHECK)

CAPABILITIES = (C.MAV_PROTOCOL_CAPABILITY_MISSION_FLOAT | C.MAV_PROTOCOL_CAPABILITY_PARAM_FLOAT |
                C.MAV_PROTOCOL_CAPABILITY_MISSION_INT | C.MAV_PROTOCOL_CAPABILITY_COMMAND_INT |
                C.MAV_PROTOCOL_CAPABILITY_SET_POSITION_TARGET_LOCAL_NED |
                C.MAV_PROTOCOL_CAPABILITY_SET_POSITION_TARGET_GLOBAL_INT |
                C.MAV_PROTOCOL_CAPABILITY_FLIGHT_TERMINATION |
                C.MAV_PROTOCOL_CAPABILITY_COMPASS_CALIBRATION | C.MAV_PROTOCOL_CAPABILITY_MAVLINK2 |
                C.MAV_PROTOCOL_CAPABILITY_MISSION_FENCE | C.MAV_PROTOCOL_CAPABILITY_MISSION_RALLY)

DEFAULT_HOME = (-35.363261, 149.165230, 584.0, 353.0)   # ArduPilot SITL CMAC


class SimConfig(object):
    def __init__(self, links=None, home=DEFAULT_HOME, speedup=1.0, rtk=False, param_drop=0.0,
                 param_file=None, seed=None, battery_pct=100.0):
        self.links = list(links) if links else ['tcpin:0.0.0.0:5760', 'udpout:127.0.0.1:14550']
        home = tuple(home)
        self.home = home if len(home) == 4 else home[:3] + (DEFAULT_HOME[3],)
        self.speedup = max(0.01, float(speedup))
        self.rtk = bool(rtk)
        self.param_drop = min(1.0, max(0.0, float(param_drop)))
        self.param_file = param_file
        self.seed = seed
        self.battery_pct = battery_pct


class Cmd(object):
    """COMMAND_LONG / COMMAND_INT normalised."""

    def __init__(self, m, is_int):
        self.command = m.command
        self.is_int = is_int
        self.p1, self.p2, self.p3, self.p4 = m.param1, m.param2, m.param3, m.param4
        if is_int:
            self.x, self.y, self.z = m.x, m.y, m.z
            self.frame = m.frame
        else:
            self.x, self.y, self.z = m.param5, m.param6, m.param7
            self.frame = None
        self.src = (m.get_srcSystem(), m.get_srcComponent())

    def latlon(self):
        if self.is_int:
            return self.x / 1e7, self.y / 1e7
        return float(self.x), float(self.y)

    def params(self):
        return [self.p1, self.p2, self.p3, self.p4, self.x, self.y, self.z]


def _isnan(v):
    return v != v


class FakeVehicle(object):
    def __init__(self, cfg):
        self.cfg = cfg
        self.rng = random.Random(cfg.seed)
        self.drop_rng = random.Random(None if cfg.seed is None else cfg.seed + 1)
        self.enc = mavlink.MAVLink(None, srcSystem=SYSID, srcComponent=COMPID)
        self.params = ParamStore(cfg.param_file)
        self.speedup = cfg.speedup
        self._running = False
        self._thread = None
        self._lock = threading.Lock()
        self.links = []
        self.sim_time = 0.0
        self.home = None
        self.mission_current = 0
        self.mission_finished = False
        lat, lon, alt, hdg = cfg.home
        self.flight = FlightModel(self, lat, lon, alt, hdg)
        self.battery = Battery(self.params.get('BATT_CAPACITY'), 4, cfg.battery_pct)
        self.missions = MissionManager(self)
        self.logs = LogStore(self, cfg.seed)
        self._statustext_id = 0
        for spec in cfg.links:
            self.links.append(create_link(spec, self._new_endpoint, self._endpoint_closed))
        self._boot(first=True)

    # ======================================================== lifecycle
    def _boot(self, first=False):
        self.sim_time = 0.0
        self.boot_wall = time.monotonic()
        self.home = None
        self.ekf_ready = False
        self.rebooting = False
        self.reboot_until = 0.0
        self.mission_current = 0
        self.mission_finished = False
        self.failsafe = {'batt_low': False, 'batt_crt': False, 'gcs': False}
        self._batt_low_t = self._batt_crt_t = 0.0
        self.last_gcs_hb = None
        self.rc_override = {}       # channel index (0-based) -> (pwm, wall time)
        self.accel_cal = None
        self.mag_cal = None
        self.motor_test = None
        self.arm_time = None
        self._gps_noise = [0.0, 0.0, 0.0]
        self._boot_texts = [
            (0.4, SEV_INFO, 'EKF3 IMU0 initialised'),
            (0.4, SEV_INFO, 'EKF3 IMU1 initialised'),
            (0.8, SEV_INFO, 'AHRS: EKF3 active'),
            (2.0, SEV_INFO, 'EKF3 IMU0 tilt alignment complete'),
            (2.0, SEV_INFO, 'EKF3 IMU1 tilt alignment complete'),
            (2.5, SEV_INFO, 'EKF3 IMU0 MAG0 initial yaw alignment complete'),
            (2.5, SEV_INFO, 'EKF3 IMU1 MAG0 initial yaw alignment complete'),
            (EKF_READY_S, SEV_INFO, 'EKF3 IMU0 origin set'),
            (EKF_READY_S, SEV_INFO, 'EKF3 IMU1 origin set'),
            (EKF_READY_S + 0.2, SEV_INFO, 'EKF3 IMU0 is using GPS'),
            (EKF_READY_S + 0.2, SEV_INFO, 'EKF3 IMU1 is using GPS'),
        ]
        if not first:
            self.flight.reorigin()
            self.params.values['STAT_BOOTCNT'] = float(self.params.get('STAT_BOOTCNT') + 1)
            self.params.dirty = True
        for L in self.links:
            for ep in L.endpoints():
                self._init_endpoint_state(ep)
                ep.reset_encoder()
        self._last_tick = time.monotonic()
        for line in self.banner_lines():
            self.text(SEV_INFO, line, log_console=first)

    def start(self):
        """Run the simulator loop in a background thread (for tests)."""
        self._thread = threading.Thread(target=self.run, name='fake-vehicle', daemon=True)
        self._thread.start()
        return self

    def stop(self, timeout=3.0):
        self._running = False
        if self._thread and self._thread is not threading.current_thread():
            self._thread.join(timeout)

    def close(self):
        for L in self.links:
            try:
                L.close()
            except Exception:
                pass
        if self.params.dirty:
            self.params.save()

    def run(self):
        self._running = True
        next_tick = time.monotonic()
        self._last_tick = next_tick
        try:
            while self._running:
                self._poll(max(0.0, next_tick - time.monotonic()))
                now = time.monotonic()
                if now >= next_tick:
                    try:
                        self._tick(now)
                    except Exception:
                        log.exception('simulation tick failed (continuing)')
                    next_tick += TICK
                    if next_tick < now:
                        next_tick = now + TICK
                for L in self.links:
                    L.flush_all()
        finally:
            self.close()

    def _poll(self, timeout):
        owners = {}
        rl, wl = [], []
        for L in self.links:
            for s in L.read_sockets():
                owners[s] = L
                rl.append(s)
            for s in L.write_sockets():
                owners[s] = L
                wl.append(s)
        if not rl and not wl:
            time.sleep(timeout)
            return
        try:
            r, w, _ = select.select(rl, wl, [], timeout)
        except (OSError, ValueError):
            return
        for s in w:
            owners[s].on_writable(s)
        for s in r:
            try:
                msgs = owners[s].on_readable(s)
            except Exception:
                log.exception('link read failed')
                continue
            for ep, m in msgs:
                self._dispatch(ep, m)

    def wall_now(self):
        return time.monotonic()

    def time_boot_ms(self):
        return int(self.sim_time * 1000) & 0xFFFFFFFF

    # ======================================================== endpoints
    def _new_endpoint(self, link, name):
        ep = Endpoint(link, name)
        self._init_endpoint_state(ep)
        return ep

    def _init_endpoint_state(self, ep):
        now = time.monotonic()
        streams = {}
        for i, (name, mid, hz, grp) in enumerate(STREAMS):
            streams[name] = [1.0 / hz, now + 0.05 + 0.013 * i]
        ep.state = {'streams': streams, 'param_queue': collections.deque(), 'log_xfer': None,
                    'gcs': None}

    def _endpoint_closed(self, ep):
        self.missions.on_endpoint_closed(ep)

    def endpoints(self):
        out = []
        for L in self.links:
            out.extend(e for e in L.endpoints() if e.alive)
        return out

    def send_to(self, ep, msg):
        if self.rebooting or msg is None:
            return
        ep.send(msg)

    def broadcast(self, msg):
        if self.rebooting or msg is None:
            return
        for ep in self.endpoints():
            ep.send(msg)

    def text(self, severity, text, log_console=True):
        if log_console:
            log.info('STATUSTEXT [%s] %s', SEVERITY_NAMES.get(severity, severity), text)
        if self.logs.recorder:
            self.logs.recorder.text(text)
        raw = text.encode('ascii', 'replace')
        if len(raw) <= 50:
            self.broadcast(self.enc.statustext_encode(severity, raw.ljust(50, b'\0'), 0, 0))
            return
        self._statustext_id = (self._statustext_id % 65535) + 1
        chunks = [raw[i:i + 50] for i in range(0, len(raw), 50)]
        for seq, ch in enumerate(chunks):
            self.broadcast(self.enc.statustext_encode(severity, ch.ljust(50, b'\0'),
                                                      self._statustext_id, seq))

    def banner_lines(self):
        fc = {1: 'QUAD', 2: 'HEXA', 3: 'OCTA', 4: 'OCTAQUAD', 5: 'Y6', 7: 'TRI'}.get(
            int(self.params.get('FRAME_CLASS')), 'UNKNOWN')
        ft = {0: 'PLUS', 1: 'X', 2: 'V', 3: 'H'}.get(int(self.params.get('FRAME_TYPE')), 'X')
        return ['ArduCopter V%d.%d.%d (%s)' % (FW_VERSION + (FW_HASH,)),
                'ChibiOS: %s' % OS_HASH,
                '%s 003A002B 3137510A 39313635' % BOARD_NAME,
                'RCOut: PWM:1-14',
                'IMU0: fast sampling enabled 8.0kHz/2.0kHz',
                'Frame: %s/%s' % (fc, ft),
                'fake_vehicle.py simulator - not real hardware']

    # ======================================================== main tick
    def _tick(self, now):
        real_dt = min(0.25, max(0.0, now - self._last_tick))
        self._last_tick = now
        if self.rebooting:
            if now >= self.reboot_until:
                log.info('reboot complete')
                self._boot()
            return
        sim_dt = real_dt * self.speedup
        steps = max(1, min(400, int(math.ceil(sim_dt / SIM_STEP))))
        h = sim_dt / steps
        f = self.flight
        if h > 1e-6:
            for _ in range(steps):
                self.sim_time += h
                f.update(h)
                self.battery.update(h, f.armed, f.airborne(), f.throttle)
                self._check_failsafes(h)
                rec = self.logs.recorder
                if rec is not None:
                    rec.sample()
        self._boot_sequence()
        self._accel_cal_update(now)
        self._mag_cal_update(now)
        self.missions.update(now)
        self._gcs_failsafe(now)
        self._telemetry(now)
        self._param_stream()
        self._log_stream()
        if self.params.dirty and now - getattr(self, '_last_save', 0) > 1.0:
            self._last_save = now
            self.params.save()

    def _boot_sequence(self):
        while self._boot_texts and self.sim_time >= self._boot_texts[0][0]:
            _, sev, txt = self._boot_texts.pop(0)
            self.text(sev, txt)
            if txt == 'EKF3 IMU0 origin set':
                self.ekf_ready = True
                lat, lon, alt = self.flight.position()
                self.set_home(lat, lon, alt, quiet=True)
                self.text(SEV_INFO, 'Field Elevation Set: %.0fm' % alt)

    # ======================================================== state changes
    def set_home(self, lat, lon, alt, quiet=False):
        self.home = (lat, lon, alt)
        if not quiet:
            log.info('home set to %.7f, %.7f, %.1f m', lat, lon, alt)
        self.broadcast(self.msg_home_position())

    def arm(self, force=False):
        f = self.flight
        if f.armed:
            return True
        checks = self.params.get('ARMING_CHECK') != 0
        reason = None
        if not force:
            if not self.ekf_ready:
                reason = 'PreArm: AHRS: waiting for home'
            elif self.accel_cal or (self.mag_cal and self.mag_cal['state'] == 'running'):
                reason = 'PreArm: Calibration in progress'
            elif f.mode in F.NOT_ARMABLE:
                reason = 'PreArm: Mode not armable'
            elif checks and f.mode in F.MANUAL_THROTTLE and self._rc_value(2) > 1150:
                reason = 'PreArm: Throttle too high'
            elif checks and 0 < self.params.get('BATT_ARM_VOLT') > self.battery.voltage:
                reason = 'PreArm: Battery 1 below minimum arming voltage'
        if reason:
            self.text(SEV_CRITICAL, reason)
            log.info('arming refused: %s', reason)
            return False
        f.armed = True
        f.on_armed()
        self.arm_time = self.sim_time
        if not self.home or f.landed:
            lat, lon, alt = f.position()
            self.set_home(lat, lon, alt, quiet=True)
        self.text(SEV_INFO, 'Arming motors')
        log.info('ARMED in %s%s', mode_name(f.mode), ' (forced)' if force else '')
        self.logs.start_recording()
        self.broadcast(self.msg_heartbeat())
        return True

    def disarm(self, reason='GCS'):
        f = self.flight
        if not f.armed:
            return
        f.armed = False
        f.on_disarmed()
        if self.arm_time is not None:
            p = self.params.values
            p['STAT_FLTTIME'] = float(int(p['STAT_FLTTIME'] + self.sim_time - self.arm_time))
            self.params.dirty = True
        self.text(SEV_INFO, 'Disarming motors')
        log.info('DISARMED (%s)', reason)
        lf = self.logs.stop_recording()
        if lf:
            log.info('flight log %d recorded (%d bytes)', lf.id, lf.size)
        self.broadcast(self.msg_heartbeat())

    def set_mode(self, mode, reason='GCS'):
        f = self.flight
        if mode not in MODE_NAMES:
            self.text(SEV_WARNING, 'Mode change failed: unknown mode %d' % mode)
            return False
        name = mode_name(mode)
        fail = None
        if mode == f.mode:
            return True
        if mode == F.AUTOROTATE:
            fail = 'not available on this frame'
        elif mode in F.REQUIRES_POSITION and not self.ekf_ready:
            fail = 'requires position'
        elif mode == F.AUTO:
            if not self.missions.has_mission():
                fail = 'no mission'
            elif f.armed and f.landed and not self.missions.first_nav_is_takeoff():
                self.text(SEV_CRITICAL, 'Auto: Missing Takeoff Cmd')
                fail = 'init failed'
        elif mode == F.FOLLOW and not self.params.get('FOLL_ENABLE'):
            self.text(SEV_WARNING, 'Set FOLL_ENABLE = 1')
            fail = 'init failed'
        elif mode == F.FLOWHOLD and not self.params.get('FLOW_TYPE'):
            fail = 'init failed'
        if fail:
            self.text(SEV_WARNING, 'Mode change to %s failed: %s' % (name, fail))
            log.info('mode change to %s refused: %s', name, fail)
            return False
        old = f.mode
        f.enter_mode(mode)
        log.info('MODE %s -> %s (%s)', mode_name(old), name, reason)
        self.text(SEV_INFO, 'Mode %s' % name)
        if self.logs.recorder:
            self.logs.recorder.mode(mode)
        self.broadcast(self.msg_heartbeat())
        if mode == F.LAND and f.landed and f.armed:
            f.land_complete_at = self.sim_time + 1.0
        if mode == F.AUTO:
            start = self.mission_current
            if self.mission_finished or start < 1:
                start = 1
            self.mission_finished = False
            f.auto_start(start)
        return True

    # callbacks from the flight model
    def on_takeoff(self):
        log.info('takeoff (%s)', mode_name(self.flight.mode))

    def on_touchdown(self):
        log.info('touchdown')

    def on_mission_current(self, idx):
        self.mission_current = idx
        self.broadcast(self.msg_mission_current())

    def on_mission_item_reached(self, idx):
        log.info('mission item %d reached', idx)
        self.broadcast(self.enc.mission_item_reached_encode(idx))

    def on_mission_complete(self):
        self.mission_finished = True
        self.text(SEV_INFO, 'Mission complete')
        self.broadcast(self.msg_mission_current())

    def on_mission_changed(self):
        n = len(self.missions.items[0])
        if self.mission_current >= n:
            self.mission_current = 0
        if self.flight.auto_running() and (self.flight.auto['idx'] or 0) >= n:
            self.flight._auto_finish()
        self.broadcast(self.msg_mission_current())

    def set_mission_current(self, seq):
        n = len(self.missions.items[0])
        if seq < 0 or seq >= max(1, n):
            return False
        self.mission_current = seq
        self.mission_finished = False
        if self.flight.mode == F.AUTO and seq >= 1:
            self.flight.auto_set_current(seq)
        return True

    def pilot_input(self):
        """Normalised RC sticks from RC_CHANNELS_OVERRIDE / MANUAL_CONTROL."""
        ov = self._active_overrides()

        def stick(ch):
            if ch not in ov:
                return 0.0
            v = (ov[ch] - 1500) / 400.0
            if abs(v) < 0.05:
                return 0.0
            return max(-1.0, min(1.0, v))

        thr = None
        if 2 in ov:
            thr = max(0.0, min(1.0, (ov[2] - 1100) / 800.0))
        return {'roll': stick(0), 'pitch': stick(1), 'yaw': stick(3), 'thr': thr}

    def _active_overrides(self):
        now = time.monotonic()
        tmo = max(0.5, self.params.get('RC_OVERRIDE_TIME'))
        out = {}
        for ch, (pwm, t) in list(self.rc_override.items()):
            if now - t <= tmo:
                out[ch] = pwm
        return out

    def _rc_value(self, ch):
        ov = self._active_overrides()
        if ch in ov:
            return ov[ch]
        if ch == 2:
            return 1500 if (self.flight.armed and self.flight.airborne()) else 1000
        return 1500

    # ======================================================== failsafes
    def _check_failsafes(self, dt):
        f = self.flight
        if not f.armed:
            self._batt_low_t = self._batt_crt_t = 0.0
            return
        v = self.battery.voltage
        low, crt = self.params.get('BATT_LOW_VOLT'), self.params.get('BATT_CRT_VOLT')
        tmo = max(0.0, self.params.get('BATT_LOW_TIMER'))
        self._batt_low_t = self._batt_low_t + dt if (low > 0 and v < low) else 0.0
        self._batt_crt_t = self._batt_crt_t + dt if (crt > 0 and v < crt) else 0.0
        if not self.failsafe['batt_crt'] and self._batt_crt_t > tmo:
            self.failsafe['batt_crt'] = True
            self.failsafe['batt_low'] = True
            self._battery_failsafe('critical', int(self.params.get('BATT_FS_CRT_ACT')))
        elif not self.failsafe['batt_low'] and self._batt_low_t > tmo:
            self.failsafe['batt_low'] = True
            self._battery_failsafe('low', int(self.params.get('BATT_FS_LOW_ACT')))

    def _battery_failsafe(self, kind, action):
        b = self.battery
        self.text(SEV_CRITICAL, 'Battery 1 is %s %.2fV used %.0f mAh' % (kind, b.voltage, b.consumed_mah))
        self._failsafe_action(action, 'battery failsafe')

    def _failsafe_action(self, action, why):
        f = self.flight
        if action == 0:
            return
        if f.landed:
            self.disarm(why + ' (landed)')
            return
        if action == 5:
            self.disarm(why + ' (terminate)')
        elif action == 1:
            self.set_mode(F.LAND, why)
        elif action in (2, 3, 4):
            if f.mode not in (F.RTL, F.LAND):
                if not self.set_mode(F.RTL, why):
                    self.set_mode(F.LAND, why)

    def _gcs_failsafe(self, now):
        en = int(self.params.get('FS_GCS_ENABLE'))
        if not en or self.last_gcs_hb is None:
            return
        lost = now - self.last_gcs_hb > max(2.0, self.params.get('FS_GCS_TIMEOUT'))
        if lost and not self.failsafe['gcs'] and self.flight.armed:
            self.failsafe['gcs'] = True
            self.text(SEV_CRITICAL, 'GCS Failsafe')
            if en == 2 and self.flight.mode == F.AUTO:
                return
            self._failsafe_action({1: 2, 2: 2, 3: 3, 4: 4, 5: 1}.get(en, 2), 'GCS failsafe')
        elif not lost and self.failsafe['gcs']:
            self.failsafe['gcs'] = False
            self.text(SEV_INFO, 'GCS Failsafe Cleared')

    # ======================================================== telemetry
    def _telemetry(self, now):
        cache = {}
        gens = self._generators()
        for ep in self.endpoints():
            for name, slot in ep.state['streams'].items():
                interval, due = slot
                if interval <= 0 or now < due:
                    continue
                slot[1] = due + interval if due + interval > now else now + interval
                if name not in cache:
                    cache[name] = gens[name]()
                if cache[name] is not None:
                    ep.send(cache[name])

    def _generators(self):
        return {'HEARTBEAT': self.msg_heartbeat, 'SYS_STATUS': self.msg_sys_status,
                'POWER_STATUS': self.msg_power_status, 'MEMINFO': self.msg_meminfo,
                'MISSION_CURRENT': self.msg_mission_current, 'GPS_RAW_INT': self.msg_gps_raw_int,
                'NAV_CONTROLLER_OUTPUT': self.msg_nav_controller_output,
                'EXTENDED_SYS_STATE': self.msg_extended_sys_state, 'RC_CHANNELS': self.msg_rc_channels,
                'SERVO_OUTPUT_RAW': self.msg_servo_output_raw, 'RAW_IMU': self.msg_raw_imu,
                'SCALED_PRESSURE': self.msg_scaled_pressure,
                'GLOBAL_POSITION_INT': self.msg_global_position_int, 'ATTITUDE': self.msg_attitude,
                'VFR_HUD': self.msg_vfr_hud, 'SYSTEM_TIME': self.msg_system_time,
                'BATTERY_STATUS': self.msg_battery_status, 'VIBRATION': self.msg_vibration,
                'EKF_STATUS_REPORT': self.msg_ekf_status_report, 'HOME_POSITION': self.msg_home_position,
                'AUTOPILOT_VERSION': self.msg_autopilot_version}

    def message_by_id(self, msg_id):
        name = STREAM_BY_ID[msg_id][0] if msg_id in STREAM_BY_ID else None
        if msg_id == C.MAVLINK_MSG_ID_AUTOPILOT_VERSION:
            name = 'AUTOPILOT_VERSION'
        if name is None:
            return None
        return self._generators()[name]()

    def gps_fix_type(self):
        return C.GPS_FIX_TYPE_RTK_FIXED if self.cfg.rtk else C.GPS_FIX_TYPE_3D_FIX

    def gps_eph(self):
        return 10 if self.cfg.rtk else 80

    def system_status(self):
        f = self.flight
        if self.accel_cal or (self.mag_cal and self.mag_cal['state'] == 'running'):
            return C.MAV_STATE_CALIBRATING
        if any(self.failsafe.values()) and f.armed:
            return C.MAV_STATE_CRITICAL
        return C.MAV_STATE_ACTIVE if f.armed else C.MAV_STATE_STANDBY

    def msg_heartbeat(self):
        f = self.flight
        base = (C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED | C.MAV_MODE_FLAG_STABILIZE_ENABLED |
                C.MAV_MODE_FLAG_MANUAL_INPUT_ENABLED)
        if f.mode in F.POS_CONTROL:
            base |= C.MAV_MODE_FLAG_GUIDED_ENABLED
        if f.armed:
            base |= C.MAV_MODE_FLAG_SAFETY_ARMED
        return self.enc.heartbeat_encode(C.MAV_TYPE_QUADROTOR, C.MAV_AUTOPILOT_ARDUPILOTMEGA,
                                         base, f.mode, self.system_status(), 3)

    def msg_sys_status(self):
        b = self.battery
        health = SENSORS_PRESENT
        if not self.ekf_ready:
            health &= ~(C.MAV_SYS_STATUS_AHRS | C.MAV_SYS_STATUS_PREARM_CHECK)
        if self.accel_cal or self.mag_cal:
            health &= ~C.MAV_SYS_STATUS_PREARM_CHECK
        if self.failsafe['batt_low']:
            health &= ~C.MAV_SYS_STATUS_SENSOR_BATTERY
        load = int(180 + 40 * self.rng.random())
        return self.enc.sys_status_encode(SENSORS_PRESENT, SENSORS_PRESENT, health, load,
                                          int(b.voltage * 1000), int(b.current * 100),
                                          b.remaining_pct(), 0, 0, 0, 0, 0, 0)

    def msg_power_status(self):
        return self.enc.power_status_encode(int(5020 + self.rng.gauss(0, 8)), 0,
                                            C.MAV_POWER_STATUS_BRICK_VALID)

    def msg_meminfo(self):
        return self.enc.meminfo_encode(0, 65535, 191200 + int(self.rng.random() * 64))

    def msg_mission_current(self):
        n = len(self.missions.items[0])
        f = self.flight
        if n <= 1:
            state, total = C.MISSION_STATE_NO_MISSION, 65535
        else:
            total = n - 1
            if f.mode == F.AUTO and f.auto is not None:
                state = C.MISSION_STATE_COMPLETE if f.auto['complete'] else (
                    C.MISSION_STATE_PAUSED if f.paused else C.MISSION_STATE_ACTIVE)
            elif self.mission_finished:
                state = C.MISSION_STATE_COMPLETE
            else:
                state = C.MISSION_STATE_NOT_STARTED
        mission_mode = 1 if f.mode == F.AUTO else 2
        return self.enc.mission_current_encode(self.mission_current, total, state, mission_mode)

    def _gps_position(self):
        lat, lon, alt = self.flight.position()
        sigma = 0.01 if self.cfg.rtk else 0.25
        gn = self._gps_noise
        for i in range(3):
            gn[i] = 0.9 * gn[i] + self.rng.gauss(0, sigma * 0.45)
        dlat = gn[0] / F.R_EARTH
        dlon = gn[1] / (F.R_EARTH * math.cos(math.radians(lat)))
        return lat + math.degrees(dlat), lon + math.degrees(dlon), alt + gn[2] * 1.5

    def msg_gps_raw_int(self):
        f = self.flight
        lat, lon, alt = self._gps_position()
        gs = f.groundspeed()
        cog = int(math.degrees(math.atan2(f.ve, f.vn)) % 360 * 100) if gs > 0.2 else int(f.heading_deg() * 100)
        rtk = self.cfg.rtk
        return self.enc.gps_raw_int_encode(
            int(time.time() * 1e6), self.gps_fix_type(), int(lat * 1e7), int(lon * 1e7),
            int(alt * 1000), self.gps_eph(), 15 if rtk else 120, int(gs * 100), cog % 36000, 14,
            int((alt + 20.3) * 1000), 14 if rtk else 750, 20 if rtk else 1200,
            30 if rtk else 250, 0, 0)

    def msg_global_position_int(self):
        f = self.flight
        lat, lon, alt = f.position()
        return self.enc.global_position_int_encode(
            self.time_boot_ms(), int(lat * 1e7), int(lon * 1e7), int(alt * 1000),
            int(f.rel_alt() * 1000), int(f.vn * 100), int(f.ve * 100), int(-f.vu * 100),
            int(f.heading_deg() * 100) % 36000)

    def _noise(self, airborne_sigma, ground_sigma):
        return self.rng.gauss(0, airborne_sigma if self.flight.airborne() else ground_sigma)

    def msg_attitude(self):
        f = self.flight
        return self.enc.attitude_encode(
            self.time_boot_ms(), f.roll + self._noise(0.004, 0.0008),
            f.pitch + self._noise(0.004, 0.0008), F.wrap_pi(f.yaw + self._noise(0.002, 0.0005)),
            f.p + self._noise(0.01, 0.001), f.q + self._noise(0.01, 0.001), f.r + self._noise(0.005, 0.001))

    def msg_vfr_hud(self):
        f = self.flight
        gs = f.groundspeed()
        wn = f.wind_spd * math.cos(f.wind_dir)
        we = f.wind_spd * math.sin(f.wind_dir)
        aspd = math.hypot(f.vn - wn, f.ve - we) if f.airborne() else 0.0
        _, _, alt = f.position()
        return self.enc.vfr_hud_encode(aspd, gs, int(round(f.heading_deg())) % 360,
                                       int(round(f.throttle * 100)), alt, f.vu)

    def msg_battery_status(self):
        b = self.battery
        cells = b.cell_mv() + [65535] * (10 - b.cells)
        if self.failsafe['batt_crt']:
            cs = C.MAV_BATTERY_CHARGE_STATE_CRITICAL
        elif self.failsafe['batt_low']:
            cs = C.MAV_BATTERY_CHARGE_STATE_LOW
        else:
            cs = C.MAV_BATTERY_CHARGE_STATE_OK
        return self.enc.battery_status_encode(
            0, C.MAV_BATTERY_FUNCTION_ALL, C.MAV_BATTERY_TYPE_LIPO, 32767, cells,
            int(b.current * 100), int(b.consumed_mah), int(b.consumed_wh * 36),
            b.remaining_pct(), b.time_remaining(), cs, [0, 0, 0, 0], 0, 0)

    def msg_home_position(self):
        if not self.home:
            return None
        lat, lon, alt = self.home
        n, e, u = self.flight.home_neu()
        return self.enc.home_position_encode(int(lat * 1e7), int(lon * 1e7), int(alt * 1000),
                                             n, e, -u, [1.0, 0.0, 0.0, 0.0], 0.0, 0.0, 0.0,
                                             int(self.sim_time * 1e6))

    def vibration_levels(self):
        f = self.flight
        r = self.rng
        if f.armed and f.airborne():
            return (min(15, max(5, r.gauss(8.0, 1.6))), min(15, max(5, r.gauss(8.5, 1.6))),
                    min(15, max(5, r.gauss(11.0, 1.8))))
        if f.armed:
            return (r.uniform(1.5, 3.0), r.uniform(1.5, 3.0), r.uniform(2.0, 4.0))
        return (r.uniform(0.02, 0.12), r.uniform(0.02, 0.12), r.uniform(0.03, 0.15))

    def msg_vibration(self):
        vx, vy, vz = self.vibration_levels()
        return self.enc.vibration_encode(int(self.sim_time * 1e6), vx, vy, vz, 0, 0, 0)

    def msg_ekf_status_report(self):
        r = self.rng
        if self.ekf_ready:
            flags = (C.EKF_ATTITUDE | C.EKF_VELOCITY_HORIZ | C.EKF_VELOCITY_VERT |
                     C.EKF_POS_HORIZ_REL | C.EKF_POS_HORIZ_ABS | C.EKF_POS_VERT_ABS |
                     C.EKF_PRED_POS_HORIZ_REL | C.EKF_PRED_POS_HORIZ_ABS)
        else:
            flags = C.EKF_ATTITUDE | C.EKF_VELOCITY_VERT | C.EKF_POS_VERT_ABS | C.EKF_CONST_POS_MODE
        k = 0.4 if self.cfg.rtk else 1.0
        return self.enc.ekf_status_report_encode(
            flags, k * r.uniform(0.02, 0.09), k * r.uniform(0.01, 0.06), r.uniform(0.02, 0.10),
            r.uniform(0.01, 0.05), 0.0, 0.0)

    def msg_rc_channels(self):
        ov = self._active_overrides()
        ch = []
        for i in range(8):
            if i in ov:
                ch.append(int(ov[i]))
            else:
                ch.append(self._rc_value(i) + self.rng.randint(-2, 2))
        ch += [0] * 10
        return self.enc.rc_channels_encode(self.time_boot_ms(), 8, *(ch + [255]))

    def msg_servo_output_raw(self):
        f = self.flight
        pmin = int(self.params.get('MOT_PWM_MIN'))
        span = int(self.params.get('MOT_PWM_MAX')) - pmin
        mt = self.motor_test
        if mt and time.monotonic() > mt['until']:
            self.motor_test = mt = None
        if not f.armed:
            out = [pmin] * 4
            if mt:
                out[mt['motor'] - 1] = mt['pwm']
        elif f.landed:
            out = [pmin + int(span * self.params.get('MOT_SPIN_ARM'))] * 4
        else:
            smin = self.params.get('MOT_SPIN_MIN')
            base = pmin + span * (smin + (1 - smin) * f.throttle)
            rc = max(-0.08, min(0.08, 0.15 * f.p))
            pc = max(-0.08, min(0.08, 0.15 * f.q))
            yc = max(-0.08, min(0.08, 0.20 * f.r))
            # ArduCopter QUAD/X motor order: 1 FR(ccw) 2 RL(ccw) 3 FL(cw) 4 RR(cw)
            fac = [(-1, 1, 1), (1, -1, 1), (1, 1, -1), (-1, -1, -1)]
            out = [int(base + span * (r_ * rc + p_ * pc + y_ * yc) * 0.5 + self.rng.randint(-3, 3))
                   for r_, p_, y_ in fac]
        out = [max(0, min(2200, o)) for o in out]
        return self.enc.servo_output_raw_encode(int(self.sim_time * 1e6) & 0xFFFFFFFF, 0,
                                                *(out + [0] * 12))

    def msg_nav_controller_output(self):
        f = self.flight
        if f.nav_target and f.armed:
            tn, te, tu = f.nav_target
            dist = math.hypot(tn - f.n, te - f.e)
            brg = int(round(math.degrees(math.atan2(te - f.e, tn - f.n)))) if dist > 0.1 else int(f.heading_deg())
            if brg > 180:
                brg -= 360
            alt_err = tu - f.u
        else:
            dist, brg, alt_err = 0.0, 0, 0.0
        return self.enc.nav_controller_output_encode(
            math.degrees(f.des_roll), math.degrees(f.des_pitch), brg, brg,
            int(min(65535, dist)), alt_err, 0.0, 0.0)

    def msg_extended_sys_state(self):
        f = self.flight
        if f.landed or not f.armed:
            st = C.MAV_LANDED_STATE_ON_GROUND
        elif f.taking_off:
            st = C.MAV_LANDED_STATE_TAKEOFF
        elif f.landing_phase() and f.vu < -0.1:
            st = C.MAV_LANDED_STATE_LANDING
        else:
            st = C.MAV_LANDED_STATE_IN_AIR
        return self.enc.extended_sys_state_encode(C.MAV_VTOL_STATE_UNDEFINED, st)

    def msg_system_time(self):
        return self.enc.system_time_encode(int(time.time() * 1e6), self.time_boot_ms())

    def msg_raw_imu(self):
        f = self.flight
        vib = 30.0 if f.airborne() else 3.0
        r = self.rng
        g = 1000.0
        xa = -math.sin(f.pitch) * g + r.gauss(0, vib)
        ya = math.sin(f.roll) * math.cos(f.pitch) * g + r.gauss(0, vib)
        za = -math.cos(f.roll) * math.cos(f.pitch) * g + r.gauss(0, vib)
        bn, bd = 240.0, -520.0
        xm = bn * math.cos(-f.yaw) + r.gauss(0, 2)
        ym = bn * math.sin(-f.yaw) + r.gauss(0, 2)
        return self.enc.raw_imu_encode(int(self.sim_time * 1e6), int(xa), int(ya), int(za),
                                       int(f.p * 1000), int(f.q * 1000), int(f.r * 1000),
                                       int(xm), int(ym), int(bd + r.gauss(0, 2)), 0, 4500)

    def msg_scaled_pressure(self):
        _, _, alt = self.flight.position()
        press = 1013.25 * (1 - 2.25577e-5 * alt) ** 5.25588 + self.rng.gauss(0, 0.02)
        return self.enc.scaled_pressure_encode(self.time_boot_ms(), press, 0.0, 4210, 0)

    def msg_autopilot_version(self):
        major, minor, patch = FW_VERSION
        sw = (major << 24) | (minor << 16) | (patch << 8) | C.FIRMWARE_VERSION_TYPE_OFFICIAL
        return self.enc.autopilot_version_encode(
            CAPABILITIES, sw, 0, 0, BOARD_ID << 16, list(FW_HASH.encode()), [0] * 8,
            list(OS_HASH.encode()), 0x2DAE, 0x1016, 0x003A002B3137510A,
            [0x00, 0x3A, 0x00, 0x2B, 0x31, 0x37, 0x51, 0x0A, 0x39, 0x31, 0x36, 0x35] + [0] * 6)

    # ======================================================== dispatch
    def _dispatch(self, ep, m):
        if self.rebooting:
            return
        t = m.get_type()
        if (m.get_srcSystem(), m.get_srcComponent()) == (SYSID, COMPID):
            return
        tgt = getattr(m, 'target_system', None)
        if tgt is None:
            tgt = getattr(m, 'target', None)
        if tgt not in (None, 0, SYSID):
            return
        tc = getattr(m, 'target_component', None)
        if tc not in (None, 0, COMPID):
            return
        h = getattr(self, '_on_' + t, None)
        if t != 'HEARTBEAT':
            log.debug('RX %s from %d/%d via %s', t, m.get_srcSystem(), m.get_srcComponent(), ep.name)
        if h is None:
            return
        try:
            h(ep, m)
        except Exception:
            log.exception('error handling %s', t)

    def _on_HEARTBEAT(self, ep, m):
        if m.type == C.MAV_TYPE_GCS:
            self.last_gcs_hb = time.monotonic()
            if ep.state.get('gcs') != (m.get_srcSystem(), m.get_srcComponent()):
                ep.state['gcs'] = (m.get_srcSystem(), m.get_srcComponent())
                log.info('GCS heartbeat from sysid %d compid %d via %s',
                         m.get_srcSystem(), m.get_srcComponent(), ep.name)

    def _on_TIMESYNC(self, ep, m):
        if m.tc1 == 0:
            self.send_to(ep, self.enc.timesync_encode(int(time.monotonic() * 1e9), m.ts1))

    def _on_REQUEST_DATA_STREAM(self, ep, m):
        groups = set(s[3] for s in STREAMS if s[3] is not None) if m.req_stream_id == 0 else {m.req_stream_id}
        rate = m.req_message_rate if m.start_stop else 0
        now = time.monotonic()
        for name, mid, hz, grp in STREAMS:
            if grp in groups:
                ep.state['streams'][name] = [1.0 / rate if rate > 0 else 0.0, now]
        log.info('REQUEST_DATA_STREAM id=%d rate=%dHz %s via %s', m.req_stream_id,
                 m.req_message_rate, 'start' if m.start_stop else 'stop', ep.name)

    # -------------------------------------------------------- parameters
    def _param_msg(self, idx):
        p = self.params
        name = p.names[idx]
        return self.enc.param_value_encode(name.encode(), p.values[name], p.types[name], len(p), idx)

    def _on_PARAM_REQUEST_LIST(self, ep, m):
        ep.state['param_queue'] = collections.deque(range(len(self.params)))
        log.info('PARAM_REQUEST_LIST via %s (%d params%s)', ep.name, len(self.params),
                 ', drop %.0f%%' % (self.cfg.param_drop * 100) if self.cfg.param_drop else '')
        for line in self.banner_lines():
            self.send_to(ep, self.enc.statustext_encode(SEV_INFO, line.encode()[:50], 0, 0))

    def _param_stream(self):
        for ep in self.endpoints():
            q = ep.state['param_queue']
            n = PARAMS_PER_TICK
            while q and n > 0:
                idx = q.popleft()
                n -= 1
                if self.cfg.param_drop and self.drop_rng.random() < self.cfg.param_drop:
                    continue
                self.send_to(ep, self._param_msg(idx))

    def _on_PARAM_REQUEST_READ(self, ep, m):
        if m.param_index >= 0:
            idx = m.param_index if m.param_index < len(self.params) else None
        else:
            name = m.param_id.rstrip('\0') if isinstance(m.param_id, str) else m.param_id.decode().rstrip('\0')
            idx = self.params.index.get(name)
        if idx is None:
            log.debug('PARAM_REQUEST_READ for unknown %r/%d', m.param_id, m.param_index)
            return
        self.send_to(ep, self._param_msg(idx))

    def _on_PARAM_SET(self, ep, m):
        name = m.param_id.rstrip('\0') if isinstance(m.param_id, str) else m.param_id.decode().rstrip('\0')
        old = self.params.get(name)
        v = self.params.set(name, m.param_value)
        if v is None:
            log.info('PARAM_SET %s ignored (unknown parameter)', name)
            return
        log.info('PARAM_SET %s = %s (was %s)', name, _fmt(v), _fmt(old))
        self.broadcast(self._param_msg(self.params.index[name]))

    # -------------------------------------------------------- missions
    def _on_MISSION_COUNT(self, ep, m):
        self.missions.on_count(ep, m)

    def _on_MISSION_ITEM_INT(self, ep, m):
        self.missions.on_item(ep, m)

    def _on_MISSION_ITEM(self, ep, m):
        self.missions.on_item(ep, m)

    def _on_MISSION_REQUEST_LIST(self, ep, m):
        self.missions.on_request_list(ep, m)

    def _on_MISSION_REQUEST_INT(self, ep, m):
        self.missions.on_request(ep, m)

    def _on_MISSION_REQUEST(self, ep, m):
        self.missions.on_request(ep, m)

    def _on_MISSION_ACK(self, ep, m):
        self.missions.on_ack(ep, m)

    def _on_MISSION_CLEAR_ALL(self, ep, m):
        self.missions.on_clear_all(ep, m)

    def _on_MISSION_SET_CURRENT(self, ep, m):
        self.missions.on_set_current(ep, m)

    # -------------------------------------------------------- modes / guided
    def _on_SET_MODE(self, ep, m):
        if m.base_mode & C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED:
            ok = self.set_mode(int(m.custom_mode), 'GCS SET_MODE')
            res = MAV_RESULT_ACCEPTED if ok else MAV_RESULT_FAILED
        else:
            res = MAV_RESULT_FAILED
        # ArduPilot acks SET_MODE with COMMAND_ACK whose command field is the message id (11)
        self.send_to(ep, self.enc.command_ack_encode(C.MAVLINK_MSG_ID_SET_MODE, res, 0, 0,
                                                     m.get_srcSystem(), m.get_srcComponent()))

    def global_to_local(self, lat, lon, alt, frame):
        f = self.flight
        n, e = f.ll_to_ne(lat, lon)
        return n, e, f.u_from_frame(alt, frame)

    def guided_goto_global(self, lat, lon, alt, frame):
        f = self.flight
        if f.mode != F.GUIDED:
            return False
        n, e, u = self.global_to_local(lat, lon, alt, frame)
        f.guided_goto(n, e, u)
        log.info('GUIDED goto %.7f, %.7f alt %.1f (frame %d)', lat, lon, alt, frame)
        return True

    def guided_change_alt(self, alt, frame):
        f = self.flight
        if f.mode != F.GUIDED:
            return False
        g = f.guided
        tn, te = (g['target'][0], g['target'][1]) if g.get('target') else (f.n, f.e)
        f.guided_goto(tn, te, f.u_from_frame(alt, frame))
        return True

    def _on_SET_POSITION_TARGET_GLOBAL_INT(self, ep, m):
        f = self.flight
        if f.mode != F.GUIDED:
            return
        mask = m.type_mask
        pos_ign = (mask & 0x7) == 0x7
        vel_ign = (mask & 0x38) == 0x38
        yaw = None if mask & C.POSITION_TARGET_TYPEMASK_YAW_IGNORE else m.yaw
        yaw_rate = None if mask & C.POSITION_TARGET_TYPEMASK_YAW_RATE_IGNORE else m.yaw_rate
        if not pos_ign:
            n, e, u = self.global_to_local(m.lat_int / 1e7, m.lon_int / 1e7, m.alt, m.coordinate_frame)
            f.guided_goto(n, e, u, yaw)
        elif not vel_ign:
            f.guided_velocity(m.vx, m.vy, -m.vz, yaw, yaw_rate)
        elif yaw is not None or yaw_rate is not None:
            f.guided_yaw(yaw, yaw_rate)

    def _on_SET_POSITION_TARGET_LOCAL_NED(self, ep, m):
        f = self.flight
        if f.mode != F.GUIDED:
            return
        mask = m.type_mask
        pos_ign = (mask & 0x7) == 0x7
        vel_ign = (mask & 0x38) == 0x38
        yaw = None if mask & C.POSITION_TARGET_TYPEMASK_YAW_IGNORE else m.yaw
        yaw_rate = None if mask & C.POSITION_TARGET_TYPEMASK_YAW_RATE_IGNORE else m.yaw_rate
        fr = m.coordinate_frame
        body = fr in (C.MAV_FRAME_BODY_NED, C.MAV_FRAME_BODY_OFFSET_NED, C.MAV_FRAME_BODY_FRD)
        c, s = math.cos(f.yaw), math.sin(f.yaw)

        def rot(x, y):
            return (x * c - y * s, x * s + y * c) if body else (x, y)

        if not pos_ign:
            dn, de = rot(m.x, m.y)
            if fr == C.MAV_FRAME_LOCAL_NED:
                n, e, u = dn, de, -m.z
            else:  # offsets relative to the current position
                n, e, u = f.n + dn, f.e + de, f.u - m.z
            f.guided_goto(n, e, u, yaw)
        elif not vel_ign:
            vn, ve = rot(m.vx, m.vy)
            f.guided_velocity(vn, ve, -m.vz, yaw, yaw_rate)
        elif yaw is not None or yaw_rate is not None:
            f.guided_yaw(yaw, yaw_rate)

    def _on_RC_CHANNELS_OVERRIDE(self, ep, m):
        now = time.monotonic()
        for i in range(18):
            v = getattr(m, 'chan%d_raw' % (i + 1), None)
            if v is None:
                continue
            if i < 8:
                if v == 65535:
                    continue
                if v == 0:
                    self.rc_override.pop(i, None)
                    continue
            else:
                if v in (0, 65535):
                    continue
                if v == 65534:
                    self.rc_override.pop(i, None)
                    continue
            self.rc_override[i] = (v, now)

    def _on_MANUAL_CONTROL(self, ep, m):
        now = time.monotonic()
        lo, hi = 1100, 1900

        def put(ch, val):
            self.rc_override[ch] = (int(val), now)
        if m.y != 32767:
            put(0, lo + (hi - lo) * (m.y + 1000) / 2000.0)
        if m.x != 32767:
            put(1, lo + (hi - lo) * (-m.x + 1000) / 2000.0)
        if m.z != 32767:
            put(2, lo + (hi - lo) * max(0, min(1000, m.z)) / 1000.0)
        if m.r != 32767:
            put(3, lo + (hi - lo) * (m.r + 1000) / 2000.0)

    # -------------------------------------------------------- logs
    def _on_LOG_REQUEST_LIST(self, ep, m):
        logs = self.logs.logs
        log.info('LOG_REQUEST_LIST %d..%d via %s', m.start, m.end, ep.name)
        if not logs:
            self.send_to(ep, self.enc.log_entry_encode(0, 0, 0, 0, 0))
            return
        last = self.logs.last_id()
        for lf in logs:
            if m.start <= lf.id <= (last if m.end == 0xFFFF else m.end):
                self.send_to(ep, self.enc.log_entry_encode(lf.id, len(logs), last, lf.time_utc, lf.size))

    def _on_LOG_REQUEST_DATA(self, ep, m):
        lf = self.logs.get(m.id)
        if lf is None:
            log.info('LOG_REQUEST_DATA for unknown log %d', m.id)
            return
        size = lf.size
        if m.ofs >= size:
            self.send_to(ep, self.enc.log_data_encode(lf.id, m.ofs, 0, [0] * 90))
            ep.state['log_xfer'] = None
            return
        end = min(size, m.ofs + m.count)
        ep.state['log_xfer'] = {'log': lf, 'ofs': m.ofs, 'end': end}
        log.info('LOG_REQUEST_DATA log %d ofs %d count %d via %s', m.id, m.ofs, end - m.ofs, ep.name)

    def _log_stream(self):
        for ep in self.endpoints():
            x = ep.state.get('log_xfer')
            if not x:
                continue
            data = x['log'].data
            n = LOG_CHUNKS_PER_TICK
            while n > 0 and x['ofs'] < x['end']:
                cnt = min(90, x['end'] - x['ofs'])
                chunk = data[x['ofs']:x['ofs'] + cnt]
                self.send_to(ep, self.enc.log_data_encode(x['log'].id, x['ofs'], cnt,
                                                          list(chunk) + [0] * (90 - cnt)))
                x['ofs'] += cnt
                n -= 1
            if x['ofs'] >= x['end']:
                ep.state['log_xfer'] = None

    def _on_LOG_REQUEST_END(self, ep, m):
        ep.state['log_xfer'] = None
        log.info('LOG_REQUEST_END via %s', ep.name)

    def _on_LOG_ERASE(self, ep, m):
        self.logs.erase()
        for e in self.endpoints():
            e.state['log_xfer'] = None
        log.info('LOG_ERASE: all logs erased')

    # -------------------------------------------------------- commands
    def _on_COMMAND_LONG(self, ep, m):
        self._handle_command(ep, Cmd(m, False))

    def _on_COMMAND_INT(self, ep, m):
        self._handle_command(ep, Cmd(m, True))

    def _on_COMMAND_ACK(self, ep, m):
        # legacy Mission Planner accel-cal "press any key": COMMAND_ACK command=0 result=1
        ac = self.accel_cal
        if ac and ac['waiting'] and m.command == 0 and m.result == 1:
            self._accel_confirm(ac['step'])

    def _handle_command(self, ep, c):
        h = self._command_table().get(c.command)
        after = None
        if h is None:
            res = MAV_RESULT_UNSUPPORTED
        else:
            try:
                res = h(ep, c)
            except Exception:
                log.exception('command %s failed', cmd_name(c.command))
                res = MAV_RESULT_FAILED
            if isinstance(res, tuple):
                res, after = res
        quiet = c.command in (C.MAV_CMD_REQUEST_MESSAGE, C.MAV_CMD_SET_MESSAGE_INTERVAL,
                              C.MAV_CMD_ACCELCAL_VEHICLE_POS)
        (log.debug if quiet else log.info)(
            'CMD %s(%d) %s from %d/%d via %s -> %s', cmd_name(c.command), c.command,
            [_fmt(p) for p in c.params()], c.src[0], c.src[1], ep.name, result_name(res))
        self.send_to(ep, self.enc.command_ack_encode(c.command, res, 0, 0, c.src[0], c.src[1]))
        if after:
            after()

    def _command_table(self):
        return {
            C.MAV_CMD_COMPONENT_ARM_DISARM: self._cmd_arm_disarm,
            C.MAV_CMD_NAV_TAKEOFF: self._cmd_takeoff,
            C.MAV_CMD_NAV_LAND: lambda ep, c: self._result(self.set_mode(F.LAND, 'GCS NAV_LAND')),
            C.MAV_CMD_NAV_RETURN_TO_LAUNCH: lambda ep, c: self._result(self.set_mode(F.RTL, 'GCS RTL')),
            C.MAV_CMD_NAV_LOITER_UNLIM: lambda ep, c: self._result(self.set_mode(F.LOITER, 'GCS')),
            C.MAV_CMD_DO_SET_MODE: self._cmd_do_set_mode,
            C.MAV_CMD_MISSION_START: self._cmd_mission_start,
            C.MAV_CMD_DO_REPOSITION: self._cmd_reposition,
            C.MAV_CMD_DO_CHANGE_SPEED: self._cmd_change_speed,
            C.MAV_CMD_DO_SET_HOME: self._cmd_set_home,
            C.MAV_CMD_CONDITION_YAW: self._cmd_condition_yaw,
            C.MAV_CMD_REQUEST_MESSAGE: self._cmd_request_message,
            C.MAV_CMD_REQUEST_AUTOPILOT_CAPABILITIES: self._cmd_request_caps,
            C.MAV_CMD_GET_HOME_POSITION: self._cmd_get_home,
            C.MAV_CMD_SET_MESSAGE_INTERVAL: self._cmd_set_interval,
            C.MAV_CMD_GET_MESSAGE_INTERVAL: self._cmd_get_interval,
            C.MAV_CMD_PREFLIGHT_REBOOT_SHUTDOWN: self._cmd_reboot,
            C.MAV_CMD_PREFLIGHT_CALIBRATION: self._cmd_calibration,
            C.MAV_CMD_PREFLIGHT_STORAGE: self._cmd_storage,
            C.MAV_CMD_ACCELCAL_VEHICLE_POS: self._cmd_accelcal_pos,
            C.MAV_CMD_DO_START_MAG_CAL: self._cmd_start_mag_cal,
            C.MAV_CMD_DO_ACCEPT_MAG_CAL: self._cmd_accept_mag_cal,
            C.MAV_CMD_DO_CANCEL_MAG_CAL: self._cmd_cancel_mag_cal,
            C.MAV_CMD_DO_PAUSE_CONTINUE: self._cmd_pause_continue,
            C.MAV_CMD_DO_SET_MISSION_CURRENT: self._cmd_set_mission_current,
            C.MAV_CMD_DO_SET_ROI_LOCATION: self._cmd_roi,
            C.MAV_CMD_DO_SET_ROI: self._cmd_roi,
            C.MAV_CMD_DO_SET_ROI_NONE: self._cmd_roi_none,
            C.MAV_CMD_DO_MOTOR_TEST: self._cmd_motor_test,
            C.MAV_CMD_DO_FLIGHTTERMINATION: self._cmd_termination,
            C.MAV_CMD_DO_FENCE_ENABLE: lambda ep, c: MAV_RESULT_ACCEPTED,
            C.MAV_CMD_DO_SET_SERVO: lambda ep, c: MAV_RESULT_ACCEPTED,
            C.MAV_CMD_DO_SET_RELAY: lambda ep, c: MAV_RESULT_ACCEPTED,
            C.MAV_CMD_DO_AUX_FUNCTION: lambda ep, c: MAV_RESULT_ACCEPTED,
            C.MAV_CMD_DO_SEND_BANNER: self._cmd_banner,
        }

    @staticmethod
    def _result(ok):
        return MAV_RESULT_ACCEPTED if ok else MAV_RESULT_FAILED

    def _cmd_arm_disarm(self, ep, c):
        f = self.flight
        if c.p1 == 1:
            force = int(round(c.p2)) in (2989, 21196)
            if f.armed:
                return MAV_RESULT_ACCEPTED
            return MAV_RESULT_ACCEPTED if self.arm(force) else MAV_RESULT_DENIED
        if c.p1 == 0:
            force = int(round(c.p2)) in (2989, 21196)
            if not f.armed:
                return MAV_RESULT_ACCEPTED
            if f.airborne() and not force:
                self.text(SEV_WARNING, 'Disarm: vehicle is flying (use force)')
                return MAV_RESULT_FAILED
            self.disarm('GCS%s' % (' forced' if force else ''))
            return MAV_RESULT_ACCEPTED
        return MAV_RESULT_UNSUPPORTED

    def _cmd_takeoff(self, ep, c):
        f = self.flight
        alt = float(c.z)
        if not f.armed or not f.landed or f.mode not in F.USER_TAKEOFF:
            return MAV_RESULT_FAILED
        if f.mode == F.ALT_HOLD and c.p3 == 0:
            return MAV_RESULT_FAILED  # ALT_HOLD only supports "no horizontal nav" takeoff
        if _isnan(alt) or alt <= 0:
            return MAV_RESULT_FAILED
        f.user_takeoff(alt)
        log.info('takeoff to %.1f m (%s)', alt, mode_name(f.mode))
        return MAV_RESULT_ACCEPTED

    def _cmd_do_set_mode(self, ep, c):
        if int(c.p1) & C.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED:
            return self._result(self.set_mode(int(c.p2), 'GCS DO_SET_MODE'))
        return MAV_RESULT_FAILED

    def _cmd_mission_start(self, ep, c):
        if not self.missions.has_mission():
            return MAV_RESULT_FAILED
        first = int(c.p1)
        if 1 <= first < len(self.missions.items[0]):
            self.mission_current = first
            self.mission_finished = False
        if self.flight.mode == F.AUTO:
            if not self.flight.auto_running():
                self.flight.auto_start(self.mission_current or 1)
            return MAV_RESULT_ACCEPTED
        return self._result(self.set_mode(F.AUTO, 'GCS MISSION_START'))

    def _cmd_reposition(self, ep, c):
        f = self.flight
        if f.mode != F.GUIDED:
            if not (int(c.p2) & C.MAV_DO_REPOSITION_FLAGS_CHANGE_MODE):
                return MAV_RESULT_DENIED
            if not self.set_mode(F.GUIDED, 'GCS DO_REPOSITION'):
                return MAV_RESULT_FAILED
        lat, lon = c.latlon()
        if lat == 0 and lon == 0:
            lat, lon, _ = f.position()
        frame = c.frame if c.frame is not None else C.MAV_FRAME_GLOBAL_RELATIVE_ALT
        if _isnan(c.z):
            u = f.u
            n, e = f.ll_to_ne(lat, lon)
        else:
            n, e, u = self.global_to_local(lat, lon, c.z, frame)
        if c.p1 > 0:
            f.set_speed(1, c.p1)
        yaw = None if _isnan(c.p4) else math.radians(c.p4)
        f.guided_goto(n, e, u, yaw)
        return MAV_RESULT_ACCEPTED

    def _cmd_change_speed(self, ep, c):
        return self._result(self.flight.set_speed(int(c.p1), c.p2))

    def _cmd_set_home(self, ep, c):
        f = self.flight
        lat, lon = c.latlon()
        if int(c.p1) == 1 or (lat == 0 and lon == 0):
            lat, lon, alt = f.position()
        else:
            frame = c.frame if c.frame is not None else C.MAV_FRAME_GLOBAL
            alt = f.ground_amsl + f.u_from_frame(c.z, frame)
            if abs(lat) > 90 or abs(lon) > 180:
                return MAV_RESULT_FAILED
        self.set_home(lat, lon, alt)
        return MAV_RESULT_ACCEPTED

    def _cmd_condition_yaw(self, ep, c):
        if not (0 <= c.p1 <= 360) or int(c.p4) not in (0, 1):
            return MAV_RESULT_FAILED
        self.flight.set_condition_yaw(c.p1, c.p2, c.p3, int(c.p4) == 1)
        return MAV_RESULT_ACCEPTED

    def _cmd_request_message(self, ep, c):
        msg = self.message_by_id(int(c.p1))
        if msg is None:
            return MAV_RESULT_FAILED
        return MAV_RESULT_ACCEPTED, (lambda: self.send_to(ep, msg))

    def _cmd_request_caps(self, ep, c):
        if int(c.p1) != 1:
            return MAV_RESULT_ACCEPTED
        return MAV_RESULT_ACCEPTED, (lambda: self.send_to(ep, self.msg_autopilot_version()))

    def _cmd_get_home(self, ep, c):
        msg = self.msg_home_position()
        if msg is None:
            return MAV_RESULT_FAILED
        return MAV_RESULT_ACCEPTED, (lambda: self.send_to(ep, msg))

    def _cmd_set_interval(self, ep, c):
        mid = int(c.p1)
        if mid not in STREAM_BY_ID:
            return MAV_RESULT_FAILED
        name, _, hz, _ = STREAM_BY_ID[mid]
        us = c.p2
        if us < 0:
            interval = 0.0
        elif us == 0:
            interval = 1.0 / hz
        else:
            interval = us / 1e6
        ep.state['streams'][name] = [interval, time.monotonic()]
        log.info('SET_MESSAGE_INTERVAL %s -> %s via %s', name,
                 'off' if interval == 0 else '%.2f Hz' % (1.0 / interval), ep.name)
        return MAV_RESULT_ACCEPTED

    def _cmd_get_interval(self, ep, c):
        mid = int(c.p1)
        if mid not in STREAM_BY_ID:
            us = 0
        else:
            iv = ep.state['streams'][STREAM_BY_ID[mid][0]][0]
            us = int(iv * 1e6) if iv > 0 else -1
        return MAV_RESULT_ACCEPTED, (lambda: self.send_to(ep, self.enc.message_interval_encode(mid, us)))

    def _cmd_reboot(self, ep, c):
        p1 = int(c.p1)
        if p1 in (1, 3):
            if self.flight.armed:
                return MAV_RESULT_FAILED
            return MAV_RESULT_ACCEPTED, self._start_reboot
        if p1 == 0:
            return MAV_RESULT_ACCEPTED
        return MAV_RESULT_UNSUPPORTED

    def _start_reboot(self):
        log.info('REBOOT requested: going silent for %.0f s', REBOOT_SILENCE)
        for L in self.links:
            L.flush_all()
        self.rebooting = True
        self.reboot_until = time.monotonic() + REBOOT_SILENCE
        self.accel_cal = self.mag_cal = None
        self.missions.upload = None
        for ep in self.endpoints():
            ep.state['param_queue'].clear()
            ep.state['log_xfer'] = None
        if self.params.dirty:
            self.params.save()

    def _cmd_storage(self, ep, c):
        if int(c.p1) == 2:
            self.params.reset_defaults()
            self.params.save()
            self.text(SEV_WARNING, 'Parameters reset to defaults, reboot required')
        return MAV_RESULT_ACCEPTED

    def _cmd_banner(self, ep, c):
        for line in self.banner_lines():
            self.text(SEV_INFO, line, log_console=False)
        return MAV_RESULT_ACCEPTED

    def _cmd_pause_continue(self, ep, c):
        f = self.flight
        if f.mode == F.AUTO and f.auto_running():
            f.auto_pause(int(c.p1) == 0)
            self.broadcast(self.msg_mission_current())
            return MAV_RESULT_ACCEPTED
        if f.mode == F.GUIDED:
            if int(c.p1) == 0:
                f.guided_hold()
            return MAV_RESULT_ACCEPTED
        return MAV_RESULT_FAILED

    def _cmd_set_mission_current(self, ep, c):
        seq = int(c.p1)
        if int(c.p2) == 1 and self.flight.auto is not None:
            self.flight.auto['jumps'] = {}
        if not self.set_mission_current(seq):
            return MAV_RESULT_FAILED
        self.broadcast(self.msg_mission_current())
        return MAV_RESULT_ACCEPTED

    def _cmd_roi(self, ep, c):
        lat, lon = c.latlon()
        if lat == 0 and lon == 0:
            self.flight.roi = None
        else:
            self.flight.roi = self.flight.ll_to_ne(lat, lon)
        return MAV_RESULT_ACCEPTED

    def _cmd_roi_none(self, ep, c):
        self.flight.roi = None
        return MAV_RESULT_ACCEPTED

    def _cmd_motor_test(self, ep, c):
        if self.flight.armed:
            return MAV_RESULT_FAILED
        motor = int(c.p1)
        if not 1 <= motor <= 4:
            return MAV_RESULT_FAILED
        ttype, val, dur = int(c.p2), c.p3, max(0.0, min(30.0, c.p4))
        pmin = self.params.get('MOT_PWM_MIN')
        span = self.params.get('MOT_PWM_MAX') - pmin
        pwm = int(val) if ttype == 1 else int(pmin + span * max(0, min(100, val)) / 100.0)
        self.motor_test = {'motor': motor, 'pwm': pwm, 'until': time.monotonic() + dur}
        return MAV_RESULT_ACCEPTED

    def _cmd_termination(self, ep, c):
        if c.p1 > 0.5:
            self.text(SEV_CRITICAL, 'Flight termination')
            self.disarm('flight termination')
        return MAV_RESULT_ACCEPTED

    # -------------------------------------------------------- calibration
    def _cmd_calibration(self, ep, c):
        if self.flight.armed:
            return MAV_RESULT_FAILED
        p = [c.p1, c.p2, c.p3, c.p4, c.x, c.y, c.z]
        if all(v == 0 for v in p):
            if self.accel_cal:
                self._accel_cal_fail('Calibration cancelled')
            return MAV_RESULT_ACCEPTED
        if int(c.p1) == 1:
            self.text(SEV_INFO, 'Calibrating gyros')
            self.text(SEV_INFO, 'Gyro calibration complete')
            return MAV_RESULT_ACCEPTED
        if int(c.p3) == 1:
            self.text(SEV_INFO, 'Updating barometer calibration')
            _, _, alt = self.flight.position()
            self.params.set('BARO1_GND_PRESS', 101325.0 * (1 - 2.25577e-5 * alt) ** 5.25588)
            self.text(SEV_INFO, 'Barometer calibration complete')
            return MAV_RESULT_ACCEPTED
        if int(c.p4) == 1:
            self.text(SEV_INFO, 'Radio trim complete')
            return MAV_RESULT_ACCEPTED
        p5 = int(c.x)
        if p5 == 1:
            if self.accel_cal:
                return MAV_RESULT_TEMPORARILY_REJECTED
            self.accel_cal = {'step': 1, 'waiting': False, 'resume_at': self.sim_time, 'next_prompt': 0.0}
            log.info('6-position accel calibration started')
            return MAV_RESULT_ACCEPTED
        if p5 == 2:
            r, pt = self.rng.gauss(0, 0.01), self.rng.gauss(0, 0.01)
            self.params.set('AHRS_TRIM_X', r)
            self.params.set('AHRS_TRIM_Y', pt)
            self.text(SEV_INFO, 'Trim OK: roll=%.3f pitch=%.3f' % (r, pt))
            return MAV_RESULT_ACCEPTED
        if p5 == 4:
            self.text(SEV_INFO, 'Simple accel calibration: starting')
            self._store_accel_cal()
            self.text(SEV_INFO, 'Simple accel calibration complete')
            return MAV_RESULT_ACCEPTED
        return MAV_RESULT_UNSUPPORTED

    def _store_accel_cal(self):
        r = self.rng
        for ax in 'XYZ':
            self.params.set('INS_ACCOFFS_' + ax, r.gauss(0, 0.08))
            self.params.set('INS_ACCSCAL_' + ax, 1 + r.gauss(0, 0.003))
            self.params.set('INS_ACC2OFFS_' + ax, r.gauss(0, 0.08))
            self.params.set('INS_ACC2SCAL_' + ax, 1 + r.gauss(0, 0.003))

    def _accel_prompt(self):
        ac = self.accel_cal
        pos = ac['step']
        ac['next_prompt'] = time.monotonic() + ACCELCAL_PROMPT_REPEAT
        self.broadcast(self.enc.command_long_encode(0, 0, C.MAV_CMD_ACCELCAL_VEHICLE_POS, 0,
                                                    float(pos), 0, 0, 0, 0, 0, 0))
        self.text(SEV_INFO, 'Place vehicle %s and press any key.' % ACCEL_POS_TEXT[pos])

    def _accel_confirm(self, pos):
        ac = self.accel_cal
        if not ac or not ac['waiting'] or pos != ac['step']:
            return False
        ac['waiting'] = False
        ac['step'] += 1
        ac['resume_at'] = self.sim_time + 1.0   # sampling the position
        return True

    def _accel_cal_update(self, now):
        ac = self.accel_cal
        if not ac:
            return
        if ac['waiting']:
            if now >= ac['next_prompt']:
                self._accel_prompt()
            return
        if self.sim_time < ac['resume_at']:
            return
        if ac['step'] > 6:
            self._store_accel_cal()
            self.accel_cal = None
            self.broadcast(self.enc.command_long_encode(0, 0, C.MAV_CMD_ACCELCAL_VEHICLE_POS, 0,
                                                        float(ACCELCAL_SUCCESS), 0, 0, 0, 0, 0, 0))
            self.text(SEV_INFO, 'Calibration successful')
            return
        ac['waiting'] = True
        self._accel_prompt()

    def _accel_cal_fail(self, why):
        self.accel_cal = None
        self.broadcast(self.enc.command_long_encode(0, 0, C.MAV_CMD_ACCELCAL_VEHICLE_POS, 0,
                                                    float(ACCELCAL_FAILED), 0, 0, 0, 0, 0, 0))
        self.text(SEV_CRITICAL, why)

    def _cmd_accelcal_pos(self, ep, c):
        return self._result(self._accel_confirm(int(c.p1)))

    def _cmd_start_mag_cal(self, ep, c):
        if self.flight.armed:
            return MAV_RESULT_FAILED
        r = self.rng
        self.mag_cal = {
            'state': 'running', 'start': self.sim_time, 'delay': max(0.0, c.p4),
            'duration': 10.0, 'autosave': int(c.p3) == 1, 'next_msg': 0.0, 'reports_left': 0,
            'dir': [r.uniform(-1, 1) for _ in range(3)], 'mask': 1,
            'result': {'fitness': r.uniform(6.5, 9.5),
                       'ofs': [r.uniform(-120, 120) for _ in range(3)],
                       'diag': [1 + r.gauss(0, 0.03) for _ in range(3)],
                       'offdiag': [r.gauss(0, 0.015) for _ in range(3)],
                       'scale': 1 + r.gauss(0, 0.01)}}
        self.text(SEV_INFO, 'Mag cal started')
        return MAV_RESULT_ACCEPTED

    def _mag_cal_update(self, now):
        mc = self.mag_cal
        if not mc or now < mc['next_msg']:
            return
        if mc['state'] == 'running':
            mc['next_msg'] = now + 0.1
            el = self.sim_time - mc['start'] - mc['delay']
            if el < 0:
                status, pct = C.MAG_CAL_WAITING_TO_START, 0
            else:
                pct = min(100, int(el / mc['duration'] * 100))
                status = C.MAG_CAL_RUNNING_STEP_ONE if pct < 33 else C.MAG_CAL_RUNNING_STEP_TWO
            bits = int(80 * pct / 100)
            mask = [(0xFF if (i + 1) * 8 <= bits else (0xFF >> (8 - max(0, bits - i * 8))) & 0xFF)
                    for i in range(10)]
            d = mc['dir']
            for i in range(3):
                d[i] = max(-1.0, min(1.0, d[i] + self.rng.gauss(0, 0.2)))
            self.broadcast(self.enc.mag_cal_progress_encode(0, mc['mask'], status, 1, pct, mask, *d))
            if pct >= 100:
                mc['state'] = 'success'
                mc['reports_left'] = 3 if mc['autosave'] else 30
                if mc['autosave']:
                    self._save_mag_cal()
                    mc['state'] = 'saved'
                mc['next_msg'] = now
            return
        if mc['reports_left'] <= 0:
            if mc['state'] == 'saved':
                self.mag_cal = None
            return
        mc['reports_left'] -= 1
        mc['next_msg'] = now + 1.0
        res = mc['result']
        self.broadcast(self.enc.mag_cal_report_encode(
            0, mc['mask'], C.MAG_CAL_SUCCESS, 1 if mc['state'] == 'saved' else 0, res['fitness'],
            res['ofs'][0], res['ofs'][1], res['ofs'][2], res['diag'][0], res['diag'][1], res['diag'][2],
            res['offdiag'][0], res['offdiag'][1], res['offdiag'][2], 0.0, 0, 0, res['scale']))

    def _save_mag_cal(self):
        res = self.mag_cal['result']
        for i, ax in enumerate('XYZ'):
            self.params.set('COMPASS_OFS_' + ax, res['ofs'][i])
            self.params.set('COMPASS_DIA_' + ax, res['diag'][i])
            self.params.set('COMPASS_ODI_' + ax, res['offdiag'][i])
        self.params.set('COMPASS_SCALE', res['scale'])
        self.text(SEV_INFO, 'Compass calibration saved, reboot required')

    def _cmd_accept_mag_cal(self, ep, c):
        mc = self.mag_cal
        if not mc or mc['state'] not in ('success', 'saved'):
            return MAV_RESULT_FAILED
        if mc['state'] == 'success':
            self._save_mag_cal()
        self.mag_cal = None
        return MAV_RESULT_ACCEPTED

    def _cmd_cancel_mag_cal(self, ep, c):
        if self.mag_cal:
            self.mag_cal = None
            self.text(SEV_INFO, 'Mag cal cancelled')
        return MAV_RESULT_ACCEPTED


MAV_RESULT_TEMPORARILY_REJECTED = C.MAV_RESULT_TEMPORARILY_REJECTED


def _fmt(v):
    if isinstance(v, float):
        if math.isnan(v) or math.isinf(v):
            return str(v)
        if v == int(v) and abs(v) < 1e9:
            return str(int(v))
        return '%.6g' % v
    return str(v)
