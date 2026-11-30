"""Small shared helpers (timestamps, system resource stats)."""

from __future__ import annotations

import os
import platform
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


def utc_timestamp() -> str:
    """ISO-8601 UTC timestamp in the format used by PI_API_SPEC.md, e.g. ``2024-01-15T10:30:00Z``."""
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def _read_first_line(path: str) -> str | None:
    try:
        return Path(path).read_text(encoding="ascii").strip()
    except OSError:
        return None


def system_stats() -> dict[str, Any]:
    """CPU temperature, load and memory usage. Values are ``None`` where unavailable (e.g. Windows)."""
    stats: dict[str, Any] = {
        "platform": platform.system(),
        "cpu_temp_c": None,
        "load_avg_1m": None,
        "mem_used_percent": None,
    }
    temp = _read_first_line("/sys/class/thermal/thermal_zone0/temp")
    if temp and temp.lstrip("-").isdigit():
        stats["cpu_temp_c"] = round(int(temp) / 1000.0, 1)
    if hasattr(os, "getloadavg"):
        try:
            stats["load_avg_1m"] = round(os.getloadavg()[0], 2)
        except OSError:
            pass
    try:
        meminfo: dict[str, int] = {}
        with open("/proc/meminfo", encoding="ascii") as fh:
            for line in fh:
                key, _, rest = line.partition(":")
                meminfo[key] = int(rest.split()[0])
        total, available = meminfo["MemTotal"], meminfo["MemAvailable"]
        stats["mem_used_percent"] = round(100.0 * (total - available) / total, 1)
    except (OSError, KeyError, ValueError, ZeroDivisionError):
        pass
    return stats
