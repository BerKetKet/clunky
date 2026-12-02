#!/usr/bin/env bash
set -euo pipefail

SERIAL="${ADB_SERIAL:-32001776e8e82623}"
PKG="com.azath.reader"
OUT_DIR="${1:-/tmp/m30_snapshot_$(date +%Y%m%d_%H%M%S)}"

mkdir -p "${OUT_DIR}/kindle"
adb -s "${SERIAL}" shell "am force-stop ${PKG}" >/dev/null 2>&1 || true

echo "[snapshot] Pulling /sdcard/kindle -> ${OUT_DIR}/kindle"
adb -s "${SERIAL}" pull /sdcard/kindle/. "${OUT_DIR}/kindle/" >/dev/null

if adb -s "${SERIAL}" shell "run-as ${PKG} id >/dev/null 2>&1"; then
    echo "[snapshot] Capturing app shared_prefs and databases via run-as..."
    adb -s "${SERIAL}" exec-out "run-as ${PKG} tar -cf - shared_prefs databases 2>/dev/null" > "${OUT_DIR}/app_data.tar" || true
    if [[ ! -s "${OUT_DIR}/app_data.tar" ]]; then
        rm -f "${OUT_DIR}/app_data.tar"
    fi
else
    echo "[snapshot] Non-debuggable build; skipping internal app_data.tar (only /sdcard/kindle captured)."
fi

{
    echo "timestamp=$(date -Is)"
    echo "serial=${SERIAL}"
    echo "kindle_files=$(find "${OUT_DIR}/kindle" -maxdepth 2 -type f | wc -l)"
    echo "has_app_data=$([[ -f "${OUT_DIR}/app_data.tar" ]] && echo 1 || echo 0)"
} > "${OUT_DIR}/manifest.txt"

cat "${OUT_DIR}/manifest.txt"
echo "[snapshot] Saved to ${OUT_DIR}"
