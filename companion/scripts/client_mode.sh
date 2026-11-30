#!/usr/bin/env bash
# Leave hotspot mode and join a saved WiFi network (client mode). Run on the Pi with sudo.
#
# Usage: sudo scripts/client_mode.sh [CONNECTION_NAME]
#   CONNECTION_NAME  a saved NetworkManager profile, e.g. "gcs-HomeNet" (created by POST /api/wifi).
#                    If omitted, NetworkManager picks the best available saved network.
# Env:   IFACE=wlan0  CON=pixhawk-hotspot
#
# List saved profiles with:  nmcli -f NAME,TYPE,AUTOCONNECT-PRIORITY connection show
set -euo pipefail

IFACE="${IFACE:-wlan0}"
CON_AP="${CON:-pixhawk-hotspot}"
command -v nmcli >/dev/null || { echo "nmcli not found (NetworkManager required)" >&2; exit 1; }

nmcli connection down id "$CON_AP" >/dev/null 2>&1 || true
if [[ $# -ge 1 ]]; then
    nmcli --wait 45 connection up id "$1"
else
    # May fall back to the hotspot again if no saved client network is in range.
    nmcli --wait 45 device connect "$IFACE"
fi
echo "Active connections:"
nmcli -t -f NAME,TYPE,DEVICE connection show --active
ip -4 -brief addr show "$IFACE" || true
