"""Raspberry Pi companion-computer software for the Pixhawk_GCS Android app.

Components:
    mavlink_router  - pure-Python serial <-> UDP/TCP MAVLink router
    vehicle         - MAVLink state tracking + command helpers (sysid 1 / compid 191)
    api             - FastAPI HTTP API (PI_API_SPEC.md) on port 8000
    camera, stream  - frame capture + MJPEG server on port 8080
    detector, follow, tracking - person detection and the GUIDED-only follow controller
    wifi, ble       - nmcli WiFi provisioning over HTTP and BLE GATT
"""

__version__ = "1.0.0"
