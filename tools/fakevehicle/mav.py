"""pymavlink import shim: force MAVLink 2 + ardupilotmega before anything else."""
import os

os.environ['MAVLINK20'] = '1'
os.environ['MAVLINK_DIALECT'] = 'ardupilotmega'

from pymavlink import mavutil  # noqa: E402

mavutil.set_dialect('ardupilotmega')
mavlink = mavutil.mavlink

assert mavlink.WIRE_PROTOCOL_VERSION == '2.0', 'pymavlink did not load MAVLink 2'

SYSID = 1
COMPID = 1  # MAV_COMP_ID_AUTOPILOT1

# MAV_SEVERITY shortcuts
SEV_EMERGENCY, SEV_ALERT, SEV_CRITICAL, SEV_ERROR = 0, 1, 2, 3
SEV_WARNING, SEV_NOTICE, SEV_INFO, SEV_DEBUG = 4, 5, 6, 7

SEVERITY_NAMES = {0: 'EMERG', 1: 'ALERT', 2: 'CRIT', 3: 'ERROR',
                  4: 'WARN', 5: 'NOTICE', 6: 'INFO', 7: 'DEBUG'}


def cmd_name(cmd_id):
    """Human readable MAV_CMD name (without the MAV_CMD_ prefix)."""
    e = mavlink.enums.get('MAV_CMD', {}).get(cmd_id)
    if e is None:
        return 'CMD_%d' % cmd_id
    return e.name.replace('MAV_CMD_', '')


def result_name(res):
    e = mavlink.enums.get('MAV_RESULT', {}).get(res)
    return e.name.replace('MAV_RESULT_', '') if e else str(res)
