#!/usr/bin/env bash
# Put wlan0 into hotspot (SoftAP) mode at 192.168.4.1 for phone-based WiFi provisioning.
# Uses NetworkManager (Raspberry Pi OS Bookworm). Run on the Pi with sudo.
#
# Usage: sudo scripts/softap_mode.sh [SSID] [PASSWORD]
#   SSID      default: PixhawkGCS-<hostname>
#   PASSWORD  WPA2 passphrase, >= 8 chars. If omitted a random one is generated and printed.
# Env:   IFACE=wlan0  CON=pixhawk-hotspot  CHANNEL=6  COUNTRY=US  AUTOCONNECT=yes
#
# With AUTOCONNECT=yes the hotspot gets autoconnect-priority -10, so at boot NetworkManager joins a
# known WiFi network (priority 10, added by POST /api/wifi) when one is in range and otherwise falls
# back to this hotspot.
set -euo pipefail

IFACE="${IFACE:-wlan0}"
CON="${CON:-pixhawk-hotspot}"
CHANNEL="${CHANNEL:-6}"
AUTOCONNECT="${AUTOCONNECT:-yes}"
SSID="${1:-PixhawkGCS-$(hostname)}"
PASS="${2:-}"

if [[ -z "$PASS" ]]; then
    PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(9))')"  # 12 chars
    GENERATED=1
fi
if (( ${#PASS} < 8 )); then
    echo "password must be at least 8 characters" >&2
    exit 1
fi
command -v nmcli >/dev/null || { echo "nmcli not found (NetworkManager required)" >&2; exit 1; }

if [[ -n "${COUNTRY:-}" ]]; then
    iw reg set "$COUNTRY" || true
fi
nmcli radio wifi on
nmcli connection delete id "$CON" >/dev/null 2>&1 || true
nmcli connection add type wifi ifname "$IFACE" con-name "$CON" ssid "$SSID" \
    connection.autoconnect "$AUTOCONNECT" connection.autoconnect-priority -10 \
    802-11-wireless.mode ap 802-11-wireless.band bg 802-11-wireless.channel "$CHANNEL" \
    ipv4.method shared ipv4.addresses 192.168.4.1/24 ipv6.method disabled \
    wifi-sec.key-mgmt wpa-psk wifi-sec.psk "$PASS" \
    wifi-sec.proto rsn wifi-sec.pairwise ccmp wifi-sec.group ccmp
nmcli connection up id "$CON"

echo
echo "Hotspot is up:  SSID '$SSID'"
if [[ "${GENERATED:-0}" == 1 ]]; then
    echo "                password '$PASS'   (generated - write it down)"
fi
echo "Pi address:     192.168.4.1   (DHCP for phones via NetworkManager 'shared' mode)"
echo "API:            http://192.168.4.1:8000/api/health  (also :80 if api.extra_ports has 80)"
echo "Camera:         http://192.168.4.1:8080/stream.mjpeg"
echo "MAVLink:        UDP 192.168.4.1:14550 / TCP 192.168.4.1:5760"
