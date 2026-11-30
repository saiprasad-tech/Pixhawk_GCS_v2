"""MAVLink mission micro-service (missions, fences and rally points).

ArduPilot conventions: mission seq 0 is always the home position (what the GCS
uploads at seq 0 is replaced by the current home on download); fence (type 1)
and rally (type 2) lists are stored separately.
"""
import logging
import time

from .mav import mavlink

log = logging.getLogger('fakevehicle')

MISSION, FENCE, RALLY = 0, 1, 2
TYPE_NAMES = {0: 'mission', 1: 'fence', 2: 'rally'}
MAX_ITEMS = 718
REQUEST_TIMEOUT = 1.5
MAX_RETRIES = 5


class MissionItem(object):
    __slots__ = ('seq', 'frame', 'command', 'current', 'autocontinue', 'param1', 'param2',
                 'param3', 'param4', 'x', 'y', 'z', 'mission_type')

    def __init__(self, **kw):
        for k in self.__slots__:
            setattr(self, k, kw.get(k, 0))

    @classmethod
    def from_msg(cls, m):
        if m.get_type() == 'MISSION_ITEM':  # legacy float lat/lon
            x, y = int(round(m.x * 1e7)), int(round(m.y * 1e7))
        else:
            x, y = m.x, m.y
        return cls(seq=m.seq, frame=m.frame, command=m.command, current=m.current,
                   autocontinue=m.autocontinue, param1=m.param1, param2=m.param2,
                   param3=m.param3, param4=m.param4, x=x, y=y, z=m.z,
                   mission_type=getattr(m, 'mission_type', 0))

    def to_msg(self, enc, target_system, target_component):
        return enc.mission_item_int_encode(
            target_system, target_component, self.seq, self.frame, self.command, self.current,
            self.autocontinue, self.param1, self.param2, self.param3, self.param4,
            int(self.x), int(self.y), self.z, self.mission_type)

    def as_tuple(self):
        return tuple(getattr(self, k) for k in self.__slots__)


class MissionManager(object):
    def __init__(self, vehicle):
        self.v = vehicle
        self.items = {MISSION: [], FENCE: [], RALLY: []}
        self.upload = None
        self.last_upload_done = None  # (ep, mtype, count, wall) for duplicate final item

    # -------------------------------------------------------------- queries
    def count(self, mtype):
        if mtype == MISSION:
            return max(1, len(self.items[MISSION]))
        return len(self.items[mtype])

    def has_mission(self):
        return len(self.items[MISSION]) > 1

    def first_nav_is_takeoff(self):
        from .flight import NAV_CMDS
        for it in self.items[MISSION][1:]:
            if it.command in NAV_CMDS:
                return it.command == mavlink.MAV_CMD_NAV_TAKEOFF
        return False

    def home_item(self):
        h = self.v.home
        lat, lon, alt = h if h else (0.0, 0.0, 0.0)
        return MissionItem(seq=0, frame=mavlink.MAV_FRAME_GLOBAL, command=mavlink.MAV_CMD_NAV_WAYPOINT,
                           current=0, autocontinue=1, x=int(round(lat * 1e7)),
                           y=int(round(lon * 1e7)), z=alt, mission_type=MISSION)

    def get(self, mtype, seq):
        if mtype == MISSION and seq == 0:
            it = self.home_item()
        else:
            src = self.items[mtype][seq]
            it = MissionItem(**dict((k, getattr(src, k)) for k in MissionItem.__slots__))
        it.seq = seq
        it.mission_type = mtype
        if mtype == MISSION:
            it.current = 1 if seq == self.v.mission_current else 0
        return it

    # ------------------------------------------------------------- helpers
    def _ack(self, ep, m, result, mtype):
        self.v.send_to(ep, self.v.enc.mission_ack_encode(
            m.get_srcSystem(), m.get_srcComponent(), result, mtype))

    def _request(self, up):
        up['last_req'] = time.monotonic()
        self.v.send_to(up['ep'], self.v.enc.mission_request_int_encode(
            up['sys'], up['comp'], up['next'], up['mtype']))

    def _commit(self, mtype, items):
        if mtype == MISSION:
            self.items[MISSION] = items
            self.v.params.values['MIS_TOTAL'] = float(len(items))
            self.v.on_mission_changed()
        else:
            self.items[mtype] = items
            if mtype == RALLY:
                self.v.params.values['RALLY_TOTAL'] = float(min(127, len(items)))
            if mtype == FENCE:
                self.v.params.values['FENCE_TOTAL'] = float(min(127, len(items)))

    # ------------------------------------------------------------- upload
    def on_count(self, ep, m):
        mtype = getattr(m, 'mission_type', 0)
        if mtype not in self.items:
            return self._ack(ep, m, mavlink.MAV_MISSION_UNSUPPORTED, mtype)
        up = self.upload
        if up and up['ep'] is not ep and time.monotonic() - up['last_req'] < 3.0:
            log.info('mission upload refused: another upload in progress on %s', up['ep'].name)
            return self._ack(ep, m, mavlink.MAV_MISSION_DENIED, mtype)
        if m.count == 0:
            self.upload = None
            self._commit(mtype, [])
            log.info('%s cleared (MISSION_COUNT 0) via %s', TYPE_NAMES[mtype], ep.name)
            return self._ack(ep, m, mavlink.MAV_MISSION_ACCEPTED, mtype)
        if m.count > MAX_ITEMS:
            return self._ack(ep, m, mavlink.MAV_MISSION_NO_SPACE, mtype)
        self.upload = {'ep': ep, 'sys': m.get_srcSystem(), 'comp': m.get_srcComponent(),
                       'mtype': mtype, 'count': m.count, 'items': [], 'next': 0,
                       'tries': 0, 'last_req': 0.0}
        log.info('%s upload started: %d items via %s', TYPE_NAMES[mtype], m.count, ep.name)
        self._request(self.upload)

    def on_item(self, ep, m):
        mtype = getattr(m, 'mission_type', 0)
        if mtype == MISSION and m.current in (2, 3):
            return self._guided_item(ep, m)
        up = self.upload
        if not up or up['ep'] is not ep or up['mtype'] != mtype:
            d = self.last_upload_done
            if d and d[0] is ep and d[1] == mtype and m.seq == d[2] - 1 and time.monotonic() - d[3] < 5:
                self._ack(ep, m, mavlink.MAV_MISSION_ACCEPTED, mtype)  # our ACK was lost
            else:
                log.debug('unexpected %s seq %d (no upload in progress)', m.get_type(), m.seq)
            return
        if m.seq != up['next']:
            log.debug('upload: got seq %d, want %d - re-requesting', m.seq, up['next'])
            self._request(up)
            return
        up['items'].append(MissionItem.from_msg(m))
        up['next'] += 1
        up['tries'] = 0
        if up['next'] >= up['count']:
            self.upload = None
            self.last_upload_done = (ep, mtype, up['count'], time.monotonic())
            self._commit(mtype, up['items'])
            log.info('%s upload complete: %d items', TYPE_NAMES[mtype], up['count'])
            self._ack(ep, m, mavlink.MAV_MISSION_ACCEPTED, mtype)
        else:
            self._request(up)

    def _guided_item(self, ep, m):
        """Mission Planner 'Fly To Here' (current=2) / altitude change (current=3)."""
        it = MissionItem.from_msg(m)
        if m.current == 2:
            ok = self.v.guided_goto_global(it.x / 1e7, it.y / 1e7, it.z, it.frame)
        else:
            ok = self.v.guided_change_alt(it.z, it.frame)
        self._ack(ep, m, mavlink.MAV_MISSION_ACCEPTED if ok else mavlink.MAV_MISSION_ERROR, 0)

    def update(self, now):
        up = self.upload
        if not up or now - up['last_req'] < REQUEST_TIMEOUT:
            return
        if up['tries'] >= MAX_RETRIES:
            log.warning('%s upload timed out waiting for seq %d', TYPE_NAMES[up['mtype']], up['next'])
            self.v.send_to(up['ep'], self.v.enc.mission_ack_encode(
                up['sys'], up['comp'], mavlink.MAV_MISSION_OPERATION_CANCELLED, up['mtype']))
            self.upload = None
            return
        up['tries'] += 1
        log.debug('upload: re-requesting seq %d (try %d)', up['next'], up['tries'])
        self._request(up)

    def on_endpoint_closed(self, ep):
        if self.upload and self.upload['ep'] is ep:
            self.upload = None

    # ------------------------------------------------------------ download
    def on_request_list(self, ep, m):
        mtype = getattr(m, 'mission_type', 0)
        if mtype not in self.items:
            return self._ack(ep, m, mavlink.MAV_MISSION_UNSUPPORTED, mtype)
        self.v.send_to(ep, self.v.enc.mission_count_encode(
            m.get_srcSystem(), m.get_srcComponent(), self.count(mtype), mtype))

    def on_request(self, ep, m):
        mtype = getattr(m, 'mission_type', 0)
        if mtype not in self.items:
            return self._ack(ep, m, mavlink.MAV_MISSION_UNSUPPORTED, mtype)
        if m.seq >= self.count(mtype) or (mtype != MISSION and not self.items[mtype]):
            return self._ack(ep, m, mavlink.MAV_MISSION_INVALID_SEQUENCE, mtype)
        it = self.get(mtype, m.seq)
        self.v.send_to(ep, it.to_msg(self.v.enc, m.get_srcSystem(), m.get_srcComponent()))

    def on_ack(self, ep, m):
        log.debug('GCS MISSION_ACK type=%d result=%d', getattr(m, 'mission_type', 0), m.type)

    # --------------------------------------------------------------- misc
    def on_clear_all(self, ep, m):
        mtype = getattr(m, 'mission_type', 0)
        types = list(self.items) if mtype == mavlink.MAV_MISSION_TYPE_ALL else [mtype]
        if any(t not in self.items for t in types):
            return self._ack(ep, m, mavlink.MAV_MISSION_UNSUPPORTED, mtype)
        for t in types:
            self._commit(t, [])
        log.info('MISSION_CLEAR_ALL (%s) via %s', 'all' if len(types) > 1 else TYPE_NAMES[mtype], ep.name)
        self._ack(ep, m, mavlink.MAV_MISSION_ACCEPTED, mtype)

    def on_set_current(self, ep, m):
        if not self.v.set_mission_current(m.seq):
            log.info('MISSION_SET_CURRENT %d rejected (out of range)', m.seq)
            return
        self.v.broadcast(self.v.msg_mission_current())
