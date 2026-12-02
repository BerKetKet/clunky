#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 ]]; then
    echo "Usage: $0 <snapshot_dir>" >&2
    exit 2
fi

SNAP_DIR="$1"
SERIAL="${ADB_SERIAL:-32001776e8e82623}"
PKG="com.azath.reader"

if [[ ! -d "${SNAP_DIR}/kindle" ]]; then
    echo "Snapshot missing kindle/ directory: ${SNAP_DIR}" >&2
    exit 1
fi

adb -s "${SERIAL}" shell "am force-stop ${PKG}" >/dev/null 2>&1 || true

echo "[restore] Restoring /sdcard/kindle from ${SNAP_DIR}/kindle..."
adb -s "${SERIAL}" shell "rm -rf /sdcard/kindle/*" >/dev/null 2>&1 || true
adb -s "${SERIAL}" push "${SNAP_DIR}/kindle/." /sdcard/kindle/ >/dev/null

if [[ -f "${SNAP_DIR}/app_data.tar" ]]; then
    if adb -s "${SERIAL}" shell "run-as ${PKG} id >/dev/null 2>&1"; then
        echo "[restore] Restoring shared_prefs and databases via run-as..."
        cat "${SNAP_DIR}/app_data.tar" | adb -s "${SERIAL}" shell "run-as ${PKG} tar -xf -"
    else
        echo "[restore] Warning: app_data.tar present but installed APK is not debuggable; skipped internal restore." >&2
    fi
fi

echo "[restore] Done from ${SNAP_DIR}"
