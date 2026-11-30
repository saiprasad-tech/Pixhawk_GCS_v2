"""Command line entry point for the fake ArduCopter vehicle."""
import argparse
import logging
import os
import signal
import sys

from .vehicle import FakeVehicle, SimConfig, DEFAULT_HOME

DEFAULT_PARAM_FILE = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                                  'fake_vehicle_params.json')


def parse_home(text):
    parts = [p.strip() for p in text.split(',')]
    if len(parts) not in (3, 4):
        raise argparse.ArgumentTypeError('--home expects lat,lon,alt[,heading]')
    try:
        vals = [float(p) for p in parts]
    except ValueError:
        raise argparse.ArgumentTypeError('--home values must be numbers')
    if not (-90 <= vals[0] <= 90 and -180 <= vals[1] <= 180):
        raise argparse.ArgumentTypeError('--home lat/lon out of range')
    return tuple(vals)


def build_parser():
    p = argparse.ArgumentParser(
        prog='fake_vehicle.py',
        description='Fake ArduCopter 4.5 vehicle speaking MAVLink 2 (for GCS testing).')
    p.add_argument('--link', action='append', metavar='SPEC',
                   help='mavutil-style link, repeatable: tcpin:HOST:PORT, udpin:HOST:PORT, '
                        'udpout:HOST:PORT (default: tcpin:0.0.0.0:5760 and udpout:127.0.0.1:14550)')
    p.add_argument('--home', type=parse_home, default=DEFAULT_HOME, metavar='LAT,LON,ALT[,HDG]',
                   help='home/start location, alt in m AMSL (default: ArduPilot SITL CMAC '
                        '-35.363261,149.165230,584,353)')
    p.add_argument('--speedup', type=float, default=1.0, help='simulation time scale (default 1)')
    p.add_argument('--rtk', action='store_true', help='report an RTK fixed GPS (fix 6, eph 10)')
    p.add_argument('--param-drop', type=float, default=0.0, metavar='FRAC',
                   help='randomly drop this fraction of PARAM_VALUEs while streaming a list')
    p.add_argument('--param-file', default=DEFAULT_PARAM_FILE,
                   help='JSON file for persisted parameter changes ("none" to disable; '
                        'default: tools/fake_vehicle_params.json)')
    p.add_argument('--reset-params', action='store_true',
                   help='delete the saved parameter file before starting')
    p.add_argument('--battery', type=float, default=100.0, metavar='PCT',
                   help='initial battery charge in percent (default 100)')
    p.add_argument('--seed', type=int, default=None, help='random seed (repeatable runs)')
    p.add_argument('-v', '--verbose', action='store_true', help='log every received message')
    return p


def main(argv=None):
    args = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format='%(asctime)s %(message)s', datefmt='%H:%M:%S')
    log = logging.getLogger('fakevehicle')
    param_file = None if args.param_file.lower() in ('', 'none') else args.param_file
    if args.reset_params and param_file and os.path.exists(param_file):
        os.remove(param_file)
        log.info('removed %s', param_file)
    cfg = SimConfig(links=args.link, home=args.home, speedup=args.speedup, rtk=args.rtk,
                    param_drop=args.param_drop, param_file=param_file, seed=args.seed,
                    battery_pct=args.battery)
    try:
        sim = FakeVehicle(cfg)
    except (OSError, ValueError) as e:
        log.error('startup failed: %s', e)
        return 2
    log.info('fake ArduCopter up: sysid 1 compid 1, home %.6f,%.6f %.0fm, speedup %g%s',
             cfg.home[0], cfg.home[1], cfg.home[2], cfg.speedup, ', RTK' if cfg.rtk else '')
    for L in sim.links:
        log.info('  link %s', L.describe())
    if param_file:
        log.info('  params persisted to %s', param_file)
    log.info('Ctrl-C to stop')

    def _interrupt(signum, frame):
        raise KeyboardInterrupt
    for sig in ('SIGTERM', 'SIGBREAK'):  # SIGBREAK = Ctrl-Break on Windows
        if hasattr(signal, sig):
            try:
                signal.signal(getattr(signal, sig), _interrupt)
            except (ValueError, OSError):
                pass
    try:
        sim.run()
    except KeyboardInterrupt:
        pass
    finally:
        sim.close()
    log.info('fake vehicle stopped')
    return 0


if __name__ == '__main__':
    sys.exit(main())
