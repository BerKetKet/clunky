#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MOD_SRC="${ROOT_DIR}/07_APK_EPUB_INGESTION_MOD/mod_src"
if [[ -z "${ANDROID_JAR:-}" ]]; then
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/opt/android-sdk"; do
        [[ -n "${sdk_root}" && -d "${sdk_root}/platforms" ]] || continue
        candidate="$(find "${sdk_root}/platforms" -maxdepth 2 -name android.jar | sort -V | tail -n 1)"
        if [[ -n "${candidate}" && -f "${candidate}" ]]; then
            ANDROID_JAR="${candidate}"
            break
        fi
    done
fi
if [[ -z "${ANDROID_JAR:-}" || ! -f "${ANDROID_JAR}" ]]; then
    echo "ERROR: android.jar not found (checked ANDROID_JAR, ANDROID_HOME, ANDROID_SDK_ROOT, /opt/android-sdk)" >&2
    exit 1
fi
OUT_DIR="/tmp/azath_unit_tests"

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}/stubs" "${OUT_DIR}/classes"

javac -encoding UTF-8 -source 8 -target 8 -Xlint:none \
    -cp "${ANDROID_JAR}" \
    -d "${OUT_DIR}/stubs" \
    $(find "${MOD_SRC}/stubs" -name "*.java")

javac -encoding UTF-8 -source 8 -target 8 -Xlint:none \
    -cp "${ANDROID_JAR}:${OUT_DIR}/stubs" \
    -d "${OUT_DIR}/classes" \
    $(find "${MOD_SRC}/real" -name "*.java") \
    "${ROOT_DIR}/07_APK_EPUB_INGESTION_MOD/tests/AzathUnitTests.java"

java -cp "${OUT_DIR}/classes:${ANDROID_JAR}" com.amazon.kindle.epub.tests.AzathUnitTests
