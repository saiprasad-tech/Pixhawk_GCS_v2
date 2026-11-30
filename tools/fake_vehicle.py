#!/usr/bin/env python3
"""Fake ArduCopter vehicle simulator speaking MAVLink 2 (pymavlink).

    python tools/fake_vehicle.py [--link SPEC ...] [--home lat,lon,alt] [--speedup N]
                                 [--rtk] [--param-drop 0.05] [--param-file FILE] [-v]

Defaults: tcpin:0.0.0.0:5760 and udpout:127.0.0.1:14550. See tools/README.md.
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from fakevehicle.cli import main  # noqa: E402

if __name__ == '__main__':
    sys.exit(main())
