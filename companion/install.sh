#!/usr/bin/env bash
# Install the Pixhawk companion on Raspberry Pi OS Bookworm (Pi 3B+/4/5, Zero 2 W).
#
# Usage: sudo ./install.sh [options]
#   --user NAME          account the service runs as (default: the sudo caller, else "pi")
#   --prefix DIR         install directory (default: /opt/pixhawk-companion)
#   --uart MODE          configure the GPIO14/15 UART for the Pixhawk (needs a reboot):
#                          miniuart-bt  PL011 UART on GPIO14/15, Bluetooth kept on the mini UART (BLE works)
#                          disable-bt   PL011 UART on GPIO14/15, Bluetooth disabled (no BLE provisioning)
#                          none         leave /boot/firmware/config.txt alone (default)
#   --no-models          skip downloading the MobileNet-SSD model
#   --no-service         do not install/enable the systemd unit
set -euo pipefail

PREFIX=/opt/pixhawk-companion
RUN_USER="${SUDO_USER:-pi}"
UART_MODE=none
DOWNLOAD_MODELS=1
INSTALL_SERVICE=1
CONF_DIR=/etc/pixhawk-companion

usage() { sed -n '2,12p' "$0"; }
while [[ $# -gt 0 ]]; do
    case "$1" in
        --user) RUN_USER="$2"; shift 2 ;;
        --prefix) PREFIX="$2"; shift 2 ;;
        --uart) UART_MODE="$2"; shift 2 ;;
        --no-models) DOWNLOAD_MODELS=0; shift ;;
        --no-service) INSTALL_SERVICE=0; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown option: $1" >&2; usage; exit 1 ;;
    esac
done

[[ $EUID -eq 0 ]] || { echo "please run with sudo" >&2; exit 1; }
id "$RUN_USER" >/dev/null 2>&1 || { echo "user '$RUN_USER' does not exist" >&2; exit 1; }
SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "==> Installing apt packages"
apt-get update
apt-get install -y python3-venv python3-pip python3-dev python3-numpy python3-opencv python3-lxml \
    network-manager dnsmasq-base iw bluez rsync curl
apt-get install -y python3-picamera2 || echo "WARNING: python3-picamera2 not available (non-Pi OS?); camera falls back to OpenCV/test pattern"

echo "==> Copying files to $PREFIX"
mkdir -p "$PREFIX/models"
rsync -a --delete --exclude venv --exclude models --exclude __pycache__ --exclude .pytest_cache \
    --exclude config.yaml "$SRC/" "$PREFIX/"
sed -i 's/\r$//' "$PREFIX"/*.sh "$PREFIX"/scripts/*.sh   # in case the repo was checked out on Windows
chmod +x "$PREFIX"/*.sh "$PREFIX"/scripts/*.sh

echo "==> Creating virtualenv (with system site-packages for picamera2/OpenCV/numpy from apt)"
if [[ ! -x "$PREFIX/venv/bin/python" ]]; then
    python3 -m venv --system-site-packages "$PREFIX/venv"
fi
"$PREFIX/venv/bin/pip" install --upgrade pip
"$PREFIX/venv/bin/pip" install -r "$PREFIX/requirements.txt"
"$PREFIX/venv/bin/python" -c "import cv2, numpy; print('OpenCV', cv2.__version__, 'numpy', numpy.__version__)" \
    || echo "WARNING: OpenCV/numpy import failed in the venv (camera/tracking will be degraded)"

if [[ $DOWNLOAD_MODELS -eq 1 ]]; then
    echo "==> Downloading person-detector model"
    bash "$PREFIX/scripts/download_models.sh" "$PREFIX/models" || echo "WARNING: model download failed; HOG fallback will be used"
fi

echo "==> Configuration in $CONF_DIR"
mkdir -p "$CONF_DIR"
if [[ ! -f "$CONF_DIR/config.yaml" ]]; then
    cp "$PREFIX/config.example.yaml" "$CONF_DIR/config.yaml"
    echo "    created $CONF_DIR/config.yaml (edit it)"
else
    echo "    keeping existing $CONF_DIR/config.yaml"
fi

echo "==> Permissions for user '$RUN_USER'"
for grp in dialout video netdev bluetooth; do
    if getent group "$grp" >/dev/null; then usermod -aG "$grp" "$RUN_USER"; fi
done
# Let the service user drive NetworkManager (nmcli) without root (polkit >= 0.106 JS rules, Bookworm).
mkdir -p /etc/polkit-1/rules.d
cat >/etc/polkit-1/rules.d/50-pixhawk-companion-networkmanager.rules <<EOF
// Installed by pixhawk-companion install.sh: allow '$RUN_USER' to manage NetworkManager.
polkit.addRule(function(action, subject) {
    if (action.id.indexOf("org.freedesktop.NetworkManager.") == 0 && subject.user == "$RUN_USER") {
        return polkit.Result.YES;
    }
});
EOF
chown -R "$RUN_USER": "$PREFIX"

if [[ "$UART_MODE" != none ]]; then
    echo "==> Configuring UART ($UART_MODE)"
    BOOTCFG=/boot/firmware/config.txt
    [[ -f "$BOOTCFG" ]] || BOOTCFG=/boot/config.txt
    if command -v raspi-config >/dev/null; then
        # Bookworm: separate console/hardware switches; older raspi-config: do_serial 2 (= no console, hw on)
        if raspi-config nonint do_serial_cons 1 && raspi-config nonint do_serial_hw 0; then :; else
            raspi-config nonint do_serial 2
        fi
    else
        grep -q '^enable_uart=1' "$BOOTCFG" || echo 'enable_uart=1' >>"$BOOTCFG"
        sed -i 's/console=serial0,[0-9]* //' /boot/firmware/cmdline.txt 2>/dev/null || true
    fi
    case "$UART_MODE" in
        disable-bt)
            grep -q '^dtoverlay=disable-bt' "$BOOTCFG" || echo 'dtoverlay=disable-bt' >>"$BOOTCFG"
            systemctl disable hciuart.service 2>/dev/null || true
            echo "    Bluetooth disabled -> set ble.enabled: false and use SoftAP provisioning"
            ;;
        miniuart-bt)
            grep -q '^dtoverlay=miniuart-bt' "$BOOTCFG" || echo 'dtoverlay=miniuart-bt' >>"$BOOTCFG"
            echo "    NOTE: miniuart-bt needs a fixed core clock; see README (core_freq / core_freq_min)."
            ;;
        *) echo "unknown --uart mode: $UART_MODE" >&2; exit 1 ;;
    esac
    echo "    UART changes take effect after a reboot."
fi

if [[ $INSTALL_SERVICE -eq 1 ]]; then
    echo "==> Installing systemd service"
    sed -e "s|^User=.*|User=$RUN_USER|" -e "s|/opt/pixhawk-companion|$PREFIX|g" \
        "$PREFIX/systemd/pixhawk-companion.service" >/etc/systemd/system/pixhawk-companion.service
    systemctl daemon-reload
    systemctl enable pixhawk-companion.service
    systemctl restart pixhawk-companion.service || true
    echo "    logs: journalctl -u pixhawk-companion -f"
fi

cat <<EOF

Done.
  * Wire Pixhawk TELEM2 -> Pi GPIO14/15 (TX->RX, RX->TX, GND) and set SERIAL2_PROTOCOL=2, SERIAL2_BAUD=921.
  * UART: enable it with 'sudo raspi-config' (Interface > Serial: login shell NO, hardware YES)
    or re-run with --uart miniuart-bt|disable-bt, then reboot.
  * Hotspot for provisioning: sudo $PREFIX/scripts/softap_mode.sh
  * Test:  curl http://localhost:8000/api/health
EOF
