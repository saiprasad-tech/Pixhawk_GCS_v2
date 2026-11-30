"""Kinematic multicopter model with ArduCopter-like flight-mode behaviour.

Everything here runs in *simulation* time (scaled by --speedup). Positions are
kept in a local NED-ish frame around the EKF origin: n/e metres and u = metres
above the (flat) ground at the origin altitude.
"""
import math

from .mav import mavlink, SEV_INFO, SEV_WARNING

# ---------------------------------------------------------------- flight modes
STABILIZE, ACRO, ALT_HOLD, AUTO, GUIDED, LOITER, RTL, CIRCLE = 0, 1, 2, 3, 4, 5, 6, 7
LAND, DRIFT, SPORT, FLIP, AUTOTUNE, POSHOLD, BRAKE, THROW = 9, 11, 13, 14, 15, 16, 17, 18
AVOID_ADSB, GUIDED_NOGPS, SMART_RTL, FLOWHOLD, FOLLOW, ZIGZAG = 19, 20, 21, 22, 23, 24
SYSTEMID, AUTOROTATE, AUTO_RTL, TURTLE = 25, 26, 27, 28

MODE_NAMES = {
    0: 'STABILIZE', 1: 'ACRO', 2: 'ALT_HOLD', 3: 'AUTO', 4: 'GUIDED', 5: 'LOITER',
    6: 'RTL', 7: 'CIRCLE', 9: 'LAND', 11: 'DRIFT', 13: 'SPORT', 14: 'FLIP',
    15: 'AUTOTUNE', 16: 'POSHOLD', 17: 'BRAKE', 18: 'THROW', 19: 'AVOID_ADSB',
    20: 'GUIDED_NOGPS', 21: 'SMART_RTL', 22: 'FLOWHOLD', 23: 'FOLLOW', 24: 'ZIGZAG',
    25: 'SYSTEMID', 26: 'AUTOROTATE', 27: 'AUTO_RTL', 28: 'TURTLE',
}
MODE_BY_NAME = dict((v, k) for k, v in MODE_NAMES.items())

# ArduCopter Mode::allows_arming() == false for these (GCS arming)
NOT_ARMABLE = {AUTO, LAND, RTL, CIRCLE, BRAKE, FLIP, AVOID_ADSB, SMART_RTL, FOLLOW,
               AUTOTUNE, AUTO_RTL, AUTOROTATE}
MANUAL_THROTTLE = {STABILIZE, ACRO, DRIFT, SPORT, FLIP, TURTLE}
REQUIRES_POSITION = {AUTO, GUIDED, LOITER, RTL, CIRCLE, POSHOLD, BRAKE, SMART_RTL,
                     FOLLOW, ZIGZAG, AUTO_RTL, AVOID_ADSB, THROW, FLOWHOLD}
POS_CONTROL = {AUTO, GUIDED, LOITER, RTL, CIRCLE, POSHOLD, BRAKE, SMART_RTL, FOLLOW,
               ZIGZAG, AUTO_RTL, AVOID_ADSB, THROW, LAND, FLOWHOLD}
USER_TAKEOFF = {GUIDED, LOITER, POSHOLD, ALT_HOLD, SPORT, ZIGZAG, FLOWHOLD}
RTL_LIKE = {RTL, SMART_RTL, AUTO_RTL}

# ------------------------------------------------------------- mission helpers
C = mavlink
NAV_CMDS = {C.MAV_CMD_NAV_WAYPOINT, C.MAV_CMD_NAV_LOITER_UNLIM, C.MAV_CMD_NAV_LOITER_TURNS,
            C.MAV_CMD_NAV_LOITER_TIME, C.MAV_CMD_NAV_RETURN_TO_LAUNCH, C.MAV_CMD_NAV_LAND,
            C.MAV_CMD_NAV_TAKEOFF, C.MAV_CMD_NAV_LOITER_TO_ALT, C.MAV_CMD_NAV_SPLINE_WAYPOINT,
            C.MAV_CMD_NAV_DELAY, C.MAV_CMD_NAV_GUIDED_ENABLE, C.MAV_CMD_NAV_PAYLOAD_PLACE}

# AP_Mission::Mission_Command::type()
CMD_TYPE_NAMES = {
    16: 'WP', 17: 'LoitUnlim', 18: 'LoitTurns', 19: 'LoitTime', 20: 'RTL', 21: 'Land',
    22: 'TakeOff', 31: 'LoitAltitude', 82: 'SplineWP', 93: 'Delay', 92: 'GuidedEnable',
    94: 'PayloadPlace', 112: 'CondDelay', 114: 'CondDist', 115: 'CondYaw', 177: 'Jump',
    178: 'ChangeSpeed', 179: 'SetHome', 181: 'SetRelay', 182: 'RepeatRelay', 183: 'SetServo',
    184: 'RepeatServo', 189: 'LandStart', 195: 'SetROI', 197: 'SetROI', 201: 'SetROI',
    203: 'DigiCamCtrl', 205: 'MountControl', 206: 'SetCamTrigDst', 211: 'Gripper',
    218: 'AuxFunction',
}

R_EARTH = 6378137.0
GRAVITY = 9.80665


def wrap_pi(a):
    return (a + math.pi) % (2 * math.pi) - math.pi


def clamp(v, lo, hi):
    return lo if v < lo else hi if v > hi else v


def mode_name(m):
    return MODE_NAMES.get(m, 'MODE(%d)' % m)


# ------------------------------------------------------------------- battery
_OCV = [(0.0, 3.27), (0.05, 3.61), (0.10, 3.69), (0.20, 3.73), (0.30, 3.77), (0.40, 3.80),
        (0.50, 3.84), (0.60, 3.87), (0.70, 3.92), (0.80, 3.97), (0.90, 4.06), (1.00, 4.20)]


class Battery(object):
    """4S LiPo: open-circuit curve + internal resistance sag, current ~ throttle^1.5."""
    R_PACK = 0.035

    def __init__(self, capacity_mah=5000, cells=4, start_pct=100.0):
        self.capacity = float(capacity_mah)
        self.cells = cells
        self.consumed_mah = self.capacity * (1.0 - clamp(start_pct, 0, 100) / 100.0)
        self.consumed_wh = 0.0
        self.current = 0.6
        self.voltage = self.resting_voltage()
        self.cell_offsets = [0.004, -0.003, 0.002, -0.005, 0.0, 0.0][:cells]

    def soc(self):
        return clamp(1.0 - self.consumed_mah / self.capacity, 0.0, 1.0)

    def resting_voltage(self):
        s = self.soc()
        for (s0, v0), (s1, v1) in zip(_OCV, _OCV[1:]):
            if s <= s1:
                return self.cells * (v0 + (v1 - v0) * (s - s0) / (s1 - s0))
        return self.cells * _OCV[-1][1]

    def remaining_pct(self):
        return int(round(100 * self.soc()))

    def cell_mv(self):
        per = self.voltage / self.cells
        return [int((per + o) * 1000) for o in self.cell_offsets]

    def update(self, dt, armed, airborne, throttle):
        if armed and airborne:
            i = 0.8 + 67.6 * max(0.0, throttle) ** 1.5
        elif armed:
            i = 2.4
        else:
            i = 0.55
        self.current = i
        self.consumed_mah += i * dt / 3.6
        self.voltage = max(0.0, self.resting_voltage() - i * self.R_PACK)
        self.consumed_wh += self.voltage * i * dt / 3600.0

    def time_remaining(self):
        if self.current < 1.0:
            return 0
        return int(self.capacity * self.soc() / (self.current * 1000.0) * 3600)


# --------------------------------------------------------------- flight model
class FlightModel(object):
    def __init__(self, vehicle, lat, lon, alt, heading_deg):
        self.v = vehicle
        self.rng = vehicle.rng
        self.origin_lat, self.origin_lon, self.ground_amsl = lat, lon, alt
        self.n = self.e = self.u = 0.0
        self.yaw = wrap_pi(math.radians(heading_deg))
        self.wind_dir = self.rng.uniform(0, 2 * math.pi)
        self.wind_spd = 0.4
        self.reset_state()

    # ------------------------------------------------------------ state mgmt
    def reset_state(self):
        self.armed = False
        self.landed = self.u <= 0.01
        self.mode = STABILIZE
        self.vn = self.ve = self.vu = 0.0
        self.an = self.ae = self.au = 0.0
        self.roll = self.pitch = 0.0
        self.des_roll = self.des_pitch = 0.0
        self.p = self.q = self.r = 0.0
        self.throttle = 0.0
        self.nav_target = None        # (n, e, u) for NAV_CONTROLLER_OUTPUT
        self.cond_yaw = None          # {'remaining': rad, 'rate': rad/s}
        self.roi = None               # (n, e)
        self.speed_xy = self.speed_up = self.speed_dn = None
        self.landed_since = 0.0
        self.land_complete_at = None
        self.guided = {'kind': 'hold', 'target': (self.n, self.e, self.u)}
        self.rtl = None
        self.auto = None
        self.hold = None
        self.alt_hold = None
        self.circle = None
        self.paused = False
        self.taking_off = False

    def reorigin(self):
        """Reboot: the EKF origin is re-established where the vehicle sits."""
        lat, lon, _ = self.position()
        self.origin_lat, self.origin_lon = lat, lon
        self.n = self.e = 0.0
        self.reset_state()

    @property
    def P(self):
        return self.v.params.get

    # ---------------------------------------------------------- coordinates
    def ne_to_ll(self, n, e):
        lat = self.origin_lat + math.degrees(n / R_EARTH)
        lon = self.origin_lon + math.degrees(e / (R_EARTH * math.cos(math.radians(self.origin_lat))))
        return lat, lon

    def ll_to_ne(self, lat, lon):
        n = math.radians(lat - self.origin_lat) * R_EARTH
        e = math.radians(lon - self.origin_lon) * R_EARTH * math.cos(math.radians(self.origin_lat))
        return n, e

    def position(self):
        lat, lon = self.ne_to_ll(self.n, self.e)
        return lat, lon, self.ground_amsl + self.u

    def home_amsl(self):
        h = self.v.home
        return h[2] if h else self.ground_amsl

    def home_neu(self):
        h = self.v.home
        if not h:
            return 0.0, 0.0, 0.0
        n, e = self.ll_to_ne(h[0], h[1])
        return n, e, h[2] - self.ground_amsl

    def rel_alt(self):
        return self.ground_amsl + self.u - self.home_amsl()

    def u_from_frame(self, alt, frame):
        if frame in (C.MAV_FRAME_GLOBAL, C.MAV_FRAME_GLOBAL_INT):
            return alt - self.ground_amsl
        if frame in (C.MAV_FRAME_GLOBAL_TERRAIN_ALT, C.MAV_FRAME_GLOBAL_TERRAIN_ALT_INT):
            return alt
        return self.home_amsl() + alt - self.ground_amsl

    def groundspeed(self):
        return math.hypot(self.vn, self.ve)

    def heading_deg(self):
        return math.degrees(self.yaw) % 360.0

    def airborne(self):
        return not self.landed

    # --------------------------------------------------------------- speeds
    def wp_speed(self):
        return self.speed_xy or max(0.2, self.P('WPNAV_SPEED') / 100.0)

    def climb_speed(self):
        return self.speed_up or max(0.1, self.P('WPNAV_SPEED_UP') / 100.0)

    def descent_speed(self):
        return self.speed_dn or max(0.1, self.P('WPNAV_SPEED_DN') / 100.0)

    def accel_xy(self):
        return max(0.5, self.P('WPNAV_ACCEL') / 100.0)

    def accel_z(self):
        return max(0.5, self.P('PILOT_ACCEL_Z') / 100.0)

    def land_speed(self):
        if self.u > self.P('LAND_ALT_LOW') / 100.0:
            s = self.P('LAND_SPEED_HIGH') or self.P('WPNAV_SPEED_DN')
        else:
            s = self.P('LAND_SPEED')
        return max(0.2, s / 100.0)

    def set_speed(self, speed_type, speed):
        if speed <= 0:
            return False
        if speed_type in (0, 1):
            self.speed_xy = speed
        elif speed_type == 2:
            self.speed_up = speed
        elif speed_type == 3:
            self.speed_dn = speed
        return True

    def stopping_point(self, acc=None):
        acc = acc or self.accel_xy()
        v = self.groundspeed()
        if v < 0.05:
            return self.n, self.e
        s = v * v / (2 * acc)
        return self.n + self.vn / v * s, self.e + self.ve / v * s

    # ------------------------------------------------------------ mode entry
    def enter_mode(self, mode):
        self.mode = mode
        self.cond_yaw = None
        self.roi = None
        self.speed_xy = self.speed_up = self.speed_dn = None
        self.paused = False
        self.hold = None
        self.alt_hold = None
        self.land_complete_at = None
        self.nav_target = None
        if mode == GUIDED or mode in (AVOID_ADSB, GUIDED_NOGPS, FOLLOW):
            sn, se = self.stopping_point()
            self.guided = {'kind': 'hold', 'target': (sn, se, self.u)}
        elif mode in RTL_LIKE:
            self.rtl_start()
        elif mode == CIRCLE:
            self.circle_start()
        elif mode == BRAKE:
            self.hold = self.stopping_point(7.5)
        if self.landed:
            self.landed_since = self.v.sim_time

    def on_armed(self):
        self.landed_since = self.v.sim_time
        self.alt_hold = self.u
        self.hold = None
        self.land_complete_at = None
        if self.mode == GUIDED:
            self.guided = {'kind': 'hold', 'target': (self.n, self.e, self.u)}

    def on_disarmed(self):
        self.land_complete_at = None
        self.taking_off = False
        a = self.auto
        if self.mode == AUTO and a and not a.get('complete') and a.get('phase') in ('land', 'rtl'):
            self._auto_nav_complete()

    # --------------------------------------------------------- GCS requests
    def user_takeoff(self, rel_alt):
        _, _, hu = self.home_neu()
        tu = max(self.u + 0.5, hu + rel_alt)
        self.taking_off = True
        if self.mode == GUIDED:
            self.guided = {'kind': 'takeoff', 'target': (self.n, self.e, tu)}
        else:
            self.hold = (self.n, self.e)
            self.alt_hold = tu

    def guided_goto(self, n, e, u, yaw=None):
        self.guided = {'kind': 'pos', 'target': (n, e, max(0.0, u)), 'yaw': yaw,
                       't': self.v.wall_now()}
        self.cond_yaw = None

    def guided_velocity(self, vn, ve, vu, yaw=None, yaw_rate=None):
        self.guided = {'kind': 'vel', 'vel': (vn, ve, vu), 'yaw': yaw, 'yaw_rate': yaw_rate,
                       't': self.v.wall_now()}
        self.cond_yaw = None

    def guided_yaw(self, yaw=None, yaw_rate=None):
        self.guided['yaw'] = yaw
        self.guided['yaw_rate'] = yaw_rate
        self.guided['t'] = self.v.wall_now()

    def guided_hold(self):
        sn, se = self.stopping_point()
        self.guided = {'kind': 'hold', 'target': (sn, se, self.u)}

    def set_condition_yaw(self, angle_deg, rate_dps, direction, relative):
        direction = int(direction)
        if relative:
            remaining = math.radians(angle_deg) * (direction if direction != 0 else 1)
        else:
            target = math.radians(angle_deg)
            if direction == 1:
                remaining = (target - self.yaw) % (2 * math.pi)
            elif direction == -1:
                remaining = -((self.yaw - target) % (2 * math.pi))
            else:
                remaining = wrap_pi(target - self.yaw)
        rate = math.radians(rate_dps) if rate_dps > 0 else math.radians(self.P('ATC_SLEW_YAW') / 100.0)
        self.cond_yaw = {'remaining': remaining, 'rate': rate}

    # ---------------------------------------------------------------- RTL
    def rtl_start(self):
        hn, he, hu = self.home_neu()
        rtl_alt = self.P('RTL_ALT') / 100.0
        cur = self.u - hu
        target = max(rtl_alt, cur + self.P('RTL_CLIMB_MIN') / 100.0) if rtl_alt > 0 else cur
        sn, se = self.stopping_point()
        self.rtl = {'state': 'land' if self.landed else 'climb', 'alt_u': hu + target,
                    'hold': (sn, se), 't': None}
        if self.landed and self.armed:
            self.land_complete_at = self.v.sim_time + 1.0

    def _ctl_rtl(self, dt, pil):
        r = self.rtl
        if r is None:
            self.rtl_start()
            r = self.rtl
        hn, he, hu = self.home_neu()
        speed = self.P('RTL_SPEED') / 100.0 or self.wp_speed()
        acc = self.accel_xy()
        yaw = ('hold',)
        st = r['state']
        if st == 'climb':
            vn, ve, vu = self._goto(r['hold'][0], r['hold'][1], r['alt_u'], speed,
                                    self.climb_speed(), self.descent_speed(), acc)
            if abs(self.u - r['alt_u']) < 0.5:
                r['state'] = 'return'
        elif st == 'return':
            vn, ve, vu = self._goto(hn, he, r['alt_u'], speed, self.climb_speed(),
                                    self.descent_speed(), acc)
            if self.P('WP_YAW_BEHAVIOR') in (1, 3):
                yaw = self._face_target(hn, he)
            if math.hypot(hn - self.n, he - self.e) < max(1.0, self.P('WPNAV_RADIUS') / 100.0):
                r['state'] = 'loiter'
                r['t'] = self.v.sim_time
        elif st == 'loiter':
            vn, ve, vu = self._goto(hn, he, r['alt_u'], speed, self.climb_speed(),
                                    self.descent_speed(), acc)
            if self.v.sim_time - r['t'] >= self.P('RTL_LOIT_TIME') / 1000.0:
                r['state'] = 'final' if self.P('RTL_ALT_FINAL') > 0 else 'land'
        elif st == 'final':
            vn, ve, vu = self._goto(hn, he, hu + self.P('RTL_ALT_FINAL') / 100.0, speed,
                                    self.climb_speed(), self.descent_speed(), acc)
        else:  # land
            vn, ve, _ = self._goto(hn, he, self.u, speed, 1, 1, acc)
            vu = -self.land_speed()
        return vn, ve, vu, yaw, acc

    def rtl_landing(self):
        return self.rtl is not None and self.rtl['state'] == 'land'

    # -------------------------------------------------------------- circle
    def circle_start(self):
        r = max(0.0, self.P('CIRCLE_RADIUS') / 100.0)
        cn = self.n + r * math.cos(self.yaw)
        ce = self.e + r * math.sin(self.yaw)
        ang = math.atan2(self.e - ce, self.n - cn) if r > 0.1 else 0.0
        self.circle = {'c': (cn, ce), 'r': r, 'ang': ang}
        self.alt_hold = self.u

    def _circle_step(self, dt, circ, rate_rad, speed):
        cn, ce = circ['c']
        r = circ['r']
        if r > 0.5:
            omega = math.copysign(min(abs(rate_rad), speed / r), rate_rad)
        else:
            omega = rate_rad
        circ['ang'] += omega * dt
        a = circ['ang']
        tn, te = cn + r * math.cos(a), ce + r * math.sin(a)
        ffn, ffe = -r * omega * math.sin(a), r * omega * math.cos(a)
        vn = ffn + 1.0 * (tn - self.n)
        ve = ffe + 1.0 * (te - self.e)
        s = math.hypot(vn, ve)
        lim = speed * 1.5
        if s > lim:
            vn, ve = vn / s * lim, ve / s * lim
        self.nav_target = (tn, te, self.alt_hold if self.alt_hold is not None else self.u)
        if r > 0.5:
            yaw = ('face', math.atan2(ce - self.e, cn - self.n))
        else:
            yaw = ('rate', omega)
        return vn, ve, yaw, abs(omega * dt)

    def _ctl_circle(self, dt, pil):
        rate = math.radians(self.P('CIRCLE_RATE'))
        vn, ve, yaw, _ = self._circle_step(dt, self.circle, rate, self.wp_speed())
        vu = self._alt_ctl(pil)
        return vn, ve, vu, yaw, self.accel_xy()

    # ---------------------------------------------------------- controllers
    def _z_vel(self, du, vup, vdn):
        az = self.accel_z()
        s = min(math.sqrt(2 * az * 0.8 * abs(du)), 1.5 * abs(du))
        return min(vup, s) if du > 0 else -min(vdn, s)

    def _goto(self, tn, te, tu, vxy, vup, vdn, axy):
        dn, de = tn - self.n, te - self.e
        d = math.hypot(dn, de)
        if d > 0.005:
            s = min(vxy, math.sqrt(2 * axy * 0.8 * d), 1.2 * d)
            vn, ve = dn / d * s, de / d * s
        else:
            vn = ve = 0.0
        self.nav_target = (tn, te, tu)
        return vn, ve, self._z_vel(tu - self.u, vup, vdn)

    def _face_target(self, tn, te, min_dist=2.0):
        if math.hypot(tn - self.n, te - self.e) > min_dist:
            return ('face', math.atan2(te - self.e, tn - self.n))
        return ('hold',)

    def _stick_vel(self, pil, vmax):
        fwd = -pil['pitch'] * vmax
        right = pil['roll'] * vmax
        c, s = math.cos(self.yaw), math.sin(self.yaw)
        return fwd * c - right * s, fwd * s + right * c

    def _sticks_active(self, pil):
        return abs(pil['roll']) > 0 or abs(pil['pitch']) > 0

    def _pilot_yaw(self, pil):
        if abs(pil['yaw']) > 0:
            return ('rate', pil['yaw'] * math.radians(self.P('PILOT_Y_RATE')))
        return ('hold',)

    def _pilot_climb(self, pil):
        thr = pil['thr']
        if thr is None:
            return 0.0
        dz = clamp(self.P('THR_DZ') / 1000.0, 0.0, 0.3)
        up = self.P('PILOT_SPEED_UP') / 100.0
        dn = (self.P('PILOT_SPEED_DN') or self.P('PILOT_SPEED_UP')) / 100.0
        if thr > 0.5 + dz:
            return (thr - 0.5 - dz) / (0.5 - dz) * up
        if thr < 0.5 - dz:
            return -(0.5 - dz - thr) / (0.5 - dz) * dn
        return 0.0

    def _alt_ctl(self, pil):
        climb = self._pilot_climb(pil)
        if abs(climb) > 1e-3:
            self.alt_hold = None
            return climb
        if self.alt_hold is None:
            az = self.accel_z()
            self.alt_hold = max(0.0, self.u + self.vu * abs(self.vu) / (2 * az))
        return self._z_vel(self.alt_hold - self.u, self.climb_speed(), self.descent_speed())

    def _ctl_loiter(self, dt, pil):
        vmax = max(0.5, self.P('LOIT_SPEED') / 100.0)
        acc = max(0.5, self.P('LOIT_ACC_MAX') / 100.0)
        if self._sticks_active(pil):
            vn, ve = self._stick_vel(pil, vmax)
            self.hold = None
        else:
            if self.hold is None:
                self.hold = self.stopping_point(acc)
            vn, ve, _ = self._goto(self.hold[0], self.hold[1], self.u, vmax, 1, 1, acc)
        vu = self._alt_ctl(pil)
        if self.hold:
            self.nav_target = (self.hold[0], self.hold[1],
                               self.alt_hold if self.alt_hold is not None else self.u)
        return vn, ve, vu, self._pilot_yaw(pil), acc

    def _ctl_brake(self, dt, pil):
        if self.hold is None:
            self.hold = self.stopping_point(7.5)
        vn, ve, vu = self._goto(self.hold[0], self.hold[1],
                                self.alt_hold if self.alt_hold is not None else self.u,
                                self.wp_speed() * 2, self.climb_speed(), self.descent_speed(), 7.5)
        if self.alt_hold is None:
            self.alt_hold = self.u
        return vn, ve, vu, ('hold',), 7.5

    def _ctl_manual(self, dt, pil, manual_thr):
        vmax = max(0.5, self.P('LOIT_SPEED') / 100.0)
        sn, se = self._stick_vel(pil, vmax)
        drift = 0.8 * self.wind_spd
        vn = drift * math.cos(self.wind_dir) + sn
        ve = drift * math.sin(self.wind_dir) + se
        if manual_thr and pil['thr'] is not None:
            vu = (pil['thr'] - 0.5) * 2 * self.P('PILOT_SPEED_UP') / 100.0
            self.alt_hold = None
        elif manual_thr and not self.landed:
            if self.alt_hold is None:
                self.alt_hold = self.u
            # no throttle input: pilot "holds" roughly, with a slow vertical wander
            self.alt_hold = max(0.5, self.alt_hold + self.rng.gauss(0, 0.05) * dt * 5)
            vu = self._z_vel(self.alt_hold - self.u, 1.0, 1.0)
        else:
            vu = self._alt_ctl(pil)
        self.nav_target = None
        return vn, ve, vu, self._pilot_yaw(pil), 1.5

    def _ctl_land(self, dt, pil):
        acc = self.accel_xy()
        if self.P('LAND_REPOSITION') and self._sticks_active(pil):
            vn, ve = self._stick_vel(pil, 2.5)
            self.hold = None
        else:
            if self.hold is None:
                self.hold = self.stopping_point()
            vn, ve, _ = self._goto(self.hold[0], self.hold[1], self.u, self.wp_speed(), 1, 1, acc)
        self.nav_target = (self.hold or (self.n, self.e)) + (0.0,)
        return vn, ve, -self.land_speed(), self._pilot_yaw(pil), acc

    def _guided_yaw_spec(self, default):
        g = self.guided
        if g.get('yaw') is not None:
            return ('angle', g['yaw'], None)
        if g.get('yaw_rate') is not None:
            if self.v.wall_now() - g.get('t', 0) <= self.P('GUID_TIMEOUT'):
                return ('rate', g['yaw_rate'])
        return default

    def _ctl_guided(self, dt, pil):
        g = self.guided
        acc = self.accel_xy()
        kind = g['kind']
        if self.landed and kind != 'takeoff':
            return 0.0, 0.0, 0.0, ('hold',), acc
        yaw = ('hold',)
        if kind in ('takeoff', 'pos', 'hold'):
            tn, te, tu = g['target']
            vn, ve, vu = self._goto(tn, te, tu, self.wp_speed(), self.climb_speed(),
                                    self.descent_speed(), acc)
            if kind == 'takeoff':
                if abs(self.u - tu) < 0.3:
                    g['kind'] = 'hold'
                    self.taking_off = False
            elif kind == 'pos' and self.P('WP_YAW_BEHAVIOR') != 0:
                yaw = self._face_target(tn, te)
        else:  # velocity
            if self.v.wall_now() - g['t'] > self.P('GUID_TIMEOUT'):
                self.guided_hold()
                return self._ctl_guided(dt, pil)
            vn, ve, vu = g['vel']
            self.nav_target = None
        yaw = self._guided_yaw_spec(yaw)
        return vn, ve, vu, yaw, acc

    # ----------------------------------------------------------------- AUTO
    def mission(self):
        return self.v.missions.items[0]

    def auto_start(self, idx=None):
        items = self.mission()
        if idx is None or idx < 1 or idx >= len(items):
            idx = 1
        self.auto = {'idx': None, 'phase': None, 'jumps': {}, 'complete': False}
        self.paused = False
        self._auto_goto(idx)

    def auto_running(self):
        return self.mode == AUTO and self.auto is not None and not self.auto['complete']

    def auto_set_current(self, idx):
        if self.mode == AUTO and self.auto is not None:
            jumps = self.auto.get('jumps', {})
            self.auto = {'idx': None, 'phase': None, 'jumps': jumps, 'complete': False}
            self._auto_goto(idx)

    def _item_target(self, it):
        if it.x == 0 and it.y == 0:
            n, e = self.n, self.e
        else:
            n, e = self.ll_to_ne(it.x / 1e7, it.y / 1e7)
        return n, e, max(0.0, self.u_from_frame(it.z, it.frame))

    def _auto_goto(self, idx):
        items = self.mission()
        for _ in range(1000):
            if idx >= len(items) or idx < 1:
                self._auto_finish()
                return
            it = items[idx]
            if it.command in NAV_CMDS:
                self.auto['idx'] = idx
                self.v.on_mission_current(idx)
                self.v.text(SEV_INFO, 'Mission: %d %s' % (idx, CMD_TYPE_NAMES.get(it.command, '?')))
                self._auto_start_nav(it)
                return
            if it.command != C.MAV_CMD_DO_JUMP:
                self.v.text(SEV_INFO, 'Mission: %d %s' % (idx, CMD_TYPE_NAMES.get(it.command, '?')))
            nxt = self._auto_do(idx, it)
            idx = nxt if nxt is not None else idx + 1
        self._auto_finish()

    def _auto_do(self, idx, it):
        c = it.command
        if c == C.MAV_CMD_DO_JUMP:
            target, repeat = int(it.param1), int(it.param2)
            if repeat < 0:
                return target
            jumps = self.auto['jumps']
            left = jumps.get(idx, repeat)
            if left > 0:
                jumps[idx] = left - 1
                return target
            return None
        if c == C.MAV_CMD_DO_CHANGE_SPEED:
            self.set_speed(int(it.param1), it.param2)
        elif c == C.MAV_CMD_DO_SET_HOME:
            if int(it.param1) == 1 or (it.x == 0 and it.y == 0):
                self.v.set_home(*self.position())
            else:
                u = self.u_from_frame(it.z, it.frame)
                self.v.set_home(it.x / 1e7, it.y / 1e7, self.ground_amsl + u)
        elif c == C.MAV_CMD_CONDITION_YAW:
            self.set_condition_yaw(it.param1, it.param2, it.param3, it.param4)
        elif c in (C.MAV_CMD_DO_SET_ROI_LOCATION, C.MAV_CMD_DO_SET_ROI):
            if it.x or it.y:
                self.roi = self.ll_to_ne(it.x / 1e7, it.y / 1e7)
            else:
                self.roi = None
        elif c == C.MAV_CMD_DO_SET_ROI_NONE:
            self.roi = None
        return None

    def _auto_start_nav(self, it):
        a = self.auto
        c = it.command
        a.update({'item': it, 't_arrive': None, 'target': None, 'stage': None})
        radius = max(0.5, self.P('WPNAV_RADIUS') / 100.0)
        if c == C.MAV_CMD_NAV_TAKEOFF:
            _, _, hu = self.home_neu()
            tu = self.u_from_frame(it.z, it.frame)
            if tu <= self.u + 0.1 and not self.landed:
                tu = self.u
            a['phase'] = 'takeoff'
            a['target'] = (self.n, self.e, max(tu, 1.0))
            self.taking_off = self.landed
        elif c in (C.MAV_CMD_NAV_WAYPOINT, C.MAV_CMD_NAV_SPLINE_WAYPOINT):
            a['phase'] = 'wp'
            a['target'] = self._item_target(it)
            a['radius'] = it.param2 if (c == C.MAV_CMD_NAV_WAYPOINT and it.param2 > 0) else radius
            a['hold_s'] = max(0.0, it.param1) if c == C.MAV_CMD_NAV_WAYPOINT else 0.0
        elif c == C.MAV_CMD_NAV_LOITER_UNLIM:
            a['phase'] = 'loiter_unlim'
            a['target'] = self._item_target(it)
            a['radius'] = radius
        elif c == C.MAV_CMD_NAV_LOITER_TIME:
            a['phase'] = 'loiter_time'
            a['target'] = self._item_target(it)
            a['radius'] = radius
            a['hold_s'] = max(0.0, it.param1)
        elif c == C.MAV_CMD_NAV_LOITER_TO_ALT:
            a['phase'] = 'wp'
            a['target'] = self._item_target(it)
            a['radius'] = radius
            a['hold_s'] = 0.0
        elif c == C.MAV_CMD_NAV_LOITER_TURNS:
            a['phase'] = 'loiter_turns'
            a['target'] = self._item_target(it)
            r = abs(it.param3) or self.P('CIRCLE_RADIUS') / 100.0
            a['circle'] = {'c': a['target'][:2], 'r': r, 'ang': 0.0}
            a['turns'] = max(0.0, it.param1)
            a['dir'] = -1.0 if it.param3 < 0 else 1.0
            a['turned'] = 0.0
            a['stage'] = 'goto'
            a['radius'] = radius
        elif c == C.MAV_CMD_NAV_RETURN_TO_LAUNCH:
            a['phase'] = 'rtl'
            self.rtl_start()
        elif c == C.MAV_CMD_NAV_LAND:
            a['phase'] = 'land'
            if it.x or it.y:
                n, e = self.ll_to_ne(it.x / 1e7, it.y / 1e7)
                a['target'] = (n, e)
                a['stage'] = 'goto'
            else:
                a['target'] = (self.n, self.e)
                a['stage'] = 'descend'
        elif c == C.MAV_CMD_NAV_DELAY:
            a['phase'] = 'delay'
            a['hold_s'] = max(0.0, it.param1)
            a['t_arrive'] = self.v.sim_time
            a['target'] = (self.n, self.e, self.u)
        else:
            a['phase'] = 'skip'

    def _auto_nav_complete(self):
        a = self.auto
        idx = a['idx']
        self.v.on_mission_item_reached(idx)
        self._auto_goto(idx + 1)

    def _auto_finish(self):
        a = self.auto
        if a is None or a['complete']:
            return
        a['complete'] = True
        a['phase'] = 'complete'
        sn, se = self.stopping_point()
        a['target'] = (sn, se, self.u)
        self.v.on_mission_complete()
        if self.landed and self.armed:
            self.v.disarm('mission complete (landed)')

    def auto_pause(self, pause):
        self.paused = bool(pause)
        if pause:
            sn, se = self.stopping_point()
            self.hold = (sn, se)
            self.alt_hold = self.u

    def _auto_yaw(self, default):
        if self.roi:
            return self._face_target(self.roi[0], self.roi[1], 0.5)
        return default

    def _ctl_auto(self, dt, pil):
        a = self.auto
        acc = self.accel_xy()
        if a is None or a['complete'] or self.paused:
            if a is not None and a['complete'] and a.get('target'):
                tn, te, tu = a['target']
            else:
                if self.hold is None:
                    self.hold = self.stopping_point()
                if self.alt_hold is None:
                    self.alt_hold = self.u
                tn, te, tu = self.hold[0], self.hold[1], self.alt_hold
            if self.landed:
                return 0.0, 0.0, 0.0, ('hold',), acc
            vn, ve, vu = self._goto(tn, te, tu, self.wp_speed(), self.climb_speed(),
                                    self.descent_speed(), acc)
            return vn, ve, vu, ('hold',), acc
        phase = a['phase']
        if phase == 'skip':
            self._auto_nav_complete()
            return 0.0, 0.0, 0.0, ('hold',), acc
        if self.landed and phase not in ('takeoff', 'land', 'rtl'):
            return 0.0, 0.0, 0.0, ('hold',), acc
        now = self.v.sim_time
        wyb = self.P('WP_YAW_BEHAVIOR')
        yaw = ('hold',)
        if phase == 'takeoff':
            tn, te, tu = a['target']
            vn, ve, vu = self._goto(tn, te, tu, self.wp_speed(), self.climb_speed(),
                                    self.descent_speed(), acc)
            if not self.landed and self.u >= tu - 0.5:
                self.taking_off = False
                self._auto_nav_complete()
        elif phase in ('wp', 'loiter_unlim', 'loiter_time'):
            tn, te, tu = a['target']
            vn, ve, vu = self._goto(tn, te, tu, self.wp_speed(), self.climb_speed(),
                                    self.descent_speed(), acc)
            dxy = math.hypot(tn - self.n, te - self.e)
            if wyb != 0 and a['t_arrive'] is None:
                yaw = self._face_target(tn, te)
            if a['t_arrive'] is None and dxy <= a['radius'] and abs(tu - self.u) <= max(1.0, a['radius'] / 2):
                a['t_arrive'] = now
                if phase == 'wp':
                    self.v.text(SEV_INFO, 'Reached command #%d' % a['idx'])
            if a['t_arrive'] is not None and phase in ('wp', 'loiter_time'):
                if now - a['t_arrive'] >= a['hold_s']:
                    self._auto_nav_complete()
        elif phase == 'loiter_turns':
            tn, te, tu = a['target']
            circ = a['circle']
            if a['stage'] == 'goto':
                r = circ['r']
                ang = math.atan2(self.e - te, self.n - tn) if math.hypot(self.e - te, self.n - tn) > 0.5 else self.yaw
                en, ee = tn + r * math.cos(ang), te + r * math.sin(ang)
                vn, ve, vu = self._goto(en, ee, tu, self.wp_speed(), self.climb_speed(),
                                        self.descent_speed(), acc)
                yaw = self._face_target(en, ee)
                if math.hypot(en - self.n, ee - self.e) <= a['radius']:
                    circ['ang'] = ang
                    a['stage'] = 'circle'
            else:
                rate = a['dir'] * math.radians(max(5.0, abs(self.P('CIRCLE_RATE'))))
                self.alt_hold = tu
                vn, ve, yaw, dang = self._circle_step(dt, circ, rate, self.wp_speed())
                vu = self._z_vel(tu - self.u, self.climb_speed(), self.descent_speed())
                a['turned'] += dang
                if a['turned'] >= a['turns'] * 2 * math.pi:
                    self._auto_nav_complete()
        elif phase == 'rtl':
            vn, ve, vu, yaw, acc = self._ctl_rtl(dt, pil)
        elif phase == 'land':
            tn, te = a['target']
            if a['stage'] == 'goto':
                vn, ve, vu = self._goto(tn, te, self.u, self.wp_speed(), 1, 1, acc)
                yaw = self._face_target(tn, te) if wyb != 0 else yaw
                if math.hypot(tn - self.n, te - self.e) < 1.0:
                    a['stage'] = 'descend'
            else:
                vn, ve, _ = self._goto(tn, te, self.u, self.wp_speed(), 1, 1, acc)
                vu = -self.land_speed()
        elif phase == 'delay':
            tn, te, tu = a['target']
            vn, ve, vu = self._goto(tn, te, tu, self.wp_speed(), 1, 1, acc)
            if now - a['t_arrive'] >= a['hold_s']:
                self._auto_nav_complete()
        else:
            vn = ve = vu = 0.0
        return vn, ve, vu, self._auto_yaw(yaw), acc

    def landing_phase(self):
        """True when touching down should complete a landing (and disarm)."""
        if self.mode == LAND:
            return True
        if self.mode in RTL_LIKE:
            return self.rtl_landing()
        if self.mode == AUTO and self.auto and not self.auto['complete']:
            ph = self.auto.get('phase')
            return ph == 'land' or (ph == 'rtl' and self.rtl_landing())
        return False

    # ------------------------------------------------------------- dynamics
    def _controller(self, dt, pil):
        m = self.mode
        if m in (GUIDED, AVOID_ADSB, GUIDED_NOGPS, FOLLOW):
            return self._ctl_guided(dt, pil)
        if m == AUTO:
            return self._ctl_auto(dt, pil)
        if m in RTL_LIKE:
            return self._ctl_rtl(dt, pil)
        if m == LAND:
            return self._ctl_land(dt, pil)
        if m == CIRCLE:
            return self._ctl_circle(dt, pil)
        if m == BRAKE:
            return self._ctl_brake(dt, pil)
        if m in (LOITER, POSHOLD, FLOWHOLD, ZIGZAG, THROW):
            return self._ctl_loiter(dt, pil)
        if m in (ALT_HOLD, AUTOTUNE, SYSTEMID):
            return self._ctl_manual(dt, pil, False)
        return self._ctl_manual(dt, pil, True)

    def update(self, dt):
        self._wind(dt)
        if not self.armed:
            self._update_disarmed(dt)
            self._attitude(dt)
            self.throttle = 0.0
            return
        pil = self.v.pilot_input()
        vn_d, ve_d, vu_d, yawspec, axy = self._controller(dt, pil)
        if not self.armed:  # controller may have disarmed (mission complete)
            return
        if self.landed:
            if vu_d > 0.2:
                self.landed = False
                self.land_complete_at = None
                self.v.on_takeoff()
            else:
                self.vn = self.ve = self.vu = 0.0
                self.an = self.ae = self.au = 0.0
                self.throttle = 0.0
                self._attitude(dt)
                self._ground_checks(pil)
                return
        self._integrate(dt, vn_d, ve_d, vu_d, axy)
        if self.u <= 0.0 and self.vu <= 0.0:
            self._touchdown()
        self._yaw_update(dt, yawspec)
        self._attitude(dt)
        hover = self.P('MOT_THST_HOVER')
        tilt = max(0.5, math.cos(self.roll) * math.cos(self.pitch))
        self.throttle = clamp(hover * (1.0 + self.au / GRAVITY) / tilt, 0.05, 1.0)

    def _integrate(self, dt, vn_d, ve_d, vu_d, axy):
        dvn, dve = vn_d - self.vn, ve_d - self.ve
        dv = math.hypot(dvn, dve)
        lim = axy * dt
        if dv > lim:
            dvn, dve = dvn * lim / dv, dve * lim / dv
        azl = self.accel_z() * dt * 1.5
        dvu = clamp(vu_d - self.vu, -azl, azl)
        self.an, self.ae, self.au = dvn / dt, dve / dt, dvu / dt
        self.vn += dvn
        self.ve += dve
        self.vu += dvu
        self.n += self.vn * dt
        self.e += self.ve * dt
        self.u += self.vu * dt

    def _touchdown(self):
        self.u = 0.0
        self.vn = self.ve = self.vu = 0.0
        self.an = self.ae = self.au = 0.0
        self.landed = True
        self.taking_off = False
        self.landed_since = self.v.sim_time
        self.alt_hold = 0.0
        self.hold = None
        if self.landing_phase():
            self.land_complete_at = self.v.sim_time + 1.0  # land detector trigger time
        self.v.on_touchdown()

    def _ground_checks(self, pil):
        t = self.v.sim_time
        if self.land_complete_at is not None and t >= self.land_complete_at:
            self.land_complete_at = None
            self.v.disarm('landed')
            return
        delay = self.P('DISARM_DELAY')
        thr_low = pil['thr'] is None or pil['thr'] < 0.15
        if delay > 0 and thr_low and not self.taking_off and t - self.landed_since > delay:
            self.v.disarm('auto disarm (DISARM_DELAY=%d)' % delay)

    def _update_disarmed(self, dt):
        if self.u > 0.001:
            self.vu -= GRAVITY * dt
            self.vn *= 0.995
            self.ve *= 0.995
            self.n += self.vn * dt
            self.e += self.ve * dt
            self.u += self.vu * dt
            self.landed = False
            if self.u <= 0:
                self.u = 0.0
                self.vn = self.ve = self.vu = 0.0
                self.landed = True
                self.landed_since = self.v.sim_time
        else:
            self.u = 0.0
            self.vn = self.ve = self.vu = 0.0
            self.landed = True
        self.an = self.ae = self.au = 0.0

    def _yaw_update(self, dt, spec):
        old = self.yaw
        max_rate = math.radians(max(10.0, self.P('ATC_SLEW_YAW') / 100.0))
        cy = self.cond_yaw
        if cy is not None and spec[0] == 'hold' and self.mode in (GUIDED, AUTO):
            step = clamp(cy['remaining'], -cy['rate'] * dt, cy['rate'] * dt)
            cy['remaining'] -= step
            self.yaw = wrap_pi(self.yaw + step)
        elif spec[0] == 'rate':
            self.yaw = wrap_pi(self.yaw + spec[1] * dt)
        elif spec[0] in ('face', 'angle'):
            rate = spec[2] if len(spec) > 2 and spec[2] else max_rate
            err = wrap_pi(spec[1] - self.yaw)
            self.yaw = wrap_pi(self.yaw + clamp(err, -rate * dt, rate * dt))
        k = min(1.0, dt / 0.1)
        self.r += (wrap_pi(self.yaw - old) / dt - self.r) * k

    def _attitude(self, dt):
        if self.landed or not self.armed:
            dr, dp = 0.004, -0.006  # vehicle sitting slightly off-level
        else:
            kd = 0.12
            an = self.an + kd * (self.vn - self.wind_spd * math.cos(self.wind_dir))
            ae = self.ae + kd * (self.ve - self.wind_spd * math.sin(self.wind_dir))
            c, s = math.cos(self.yaw), math.sin(self.yaw)
            fwd = an * c + ae * s
            right = -an * s + ae * c
            lim = math.radians(self.P('ANGLE_MAX') / 100.0)
            dp = clamp(-math.atan2(fwd, GRAVITY), -lim, lim)
            dr = clamp(math.atan2(right, GRAVITY), -lim, lim)
        self.des_roll, self.des_pitch = dr, dp
        k = min(1.0, dt / 0.12)
        nr = self.roll + (dr - self.roll) * k
        npi = self.pitch + (dp - self.pitch) * k
        k2 = min(1.0, dt / 0.1)
        self.p += ((nr - self.roll) / dt - self.p) * k2
        self.q += ((npi - self.pitch) / dt - self.q) * k2
        self.roll, self.pitch = nr, npi

    def _wind(self, dt):
        sd = math.sqrt(dt)
        self.wind_dir = (self.wind_dir + self.rng.gauss(0, 0.03) * sd) % (2 * math.pi)
        self.wind_spd = clamp(self.wind_spd + self.rng.gauss(0, 0.05) * sd, 0.15, 0.9)
