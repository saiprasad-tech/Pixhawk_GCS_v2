#!/usr/bin/env bash
# Download the MobileNet-SSD (Caffe, PASCAL VOC, 21 classes) person-detector model.
# Model binaries are intentionally NOT committed to the repository.
#
# Usage: scripts/download_models.sh [DEST_DIR]     (default: <companion>/models)
# Source: https://github.com/chuanqi305/MobileNet-SSD (MIT licence)
set -euo pipefail

DEST="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/models}"
BASE="https://raw.githubusercontent.com/chuanqi305/MobileNet-SSD/master"
mkdir -p "$DEST"

fetch() {
    local url="$1" out="$2"
    if [[ -s "$out" ]]; then
        echo "already present: $out"
        return
    fi
    echo "downloading $url"
    if command -v curl >/dev/null 2>&1; then
        curl -fL --retry 3 -o "$out.part" "$url"
    else
        wget -q -O "$out.part" "$url"
    fi
    mv "$out.part" "$out"
}

fetch "$BASE/deploy.prototxt" "$DEST/MobileNetSSD_deploy.prototxt"
fetch "$BASE/mobilenet_iter_73000.caffemodel" "$DEST/MobileNetSSD_deploy.caffemodel"

size=$(stat -c %s "$DEST/MobileNetSSD_deploy.caffemodel" 2>/dev/null || wc -c <"$DEST/MobileNetSSD_deploy.caffemodel")
if (( size < 20000000 )); then
    echo "ERROR: caffemodel is only $size bytes (expected ~23 MB); delete it and retry" >&2
    exit 1
fi
if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$DEST"/MobileNetSSD_deploy.*
fi
echo "OK: models in $DEST (tracking.detector: auto will now use MobileNet-SSD)"
