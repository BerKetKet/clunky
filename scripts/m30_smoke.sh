#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SERIAL="${ADB_SERIAL:-32001776e8e82623}"
PKG="com.azath.reader"
N_RUNS="${N_RUNS:-5}"
OUT_TSV="${OUT_TSV:-${REPO_ROOT}/reports/data/r170_m30_smoke.tsv}"
SMOKE_EPUB_LOCAL="/tmp/r170_smoke_book_$$.epub"
SMOKE_EPUB_DEV="/sdcard/Download/r170_smoke_book.epub"

adb_cmd() {
    adb -s "${SERIAL}" "$@"
}

cleanup() {
    rm -f "${SMOKE_EPUB_LOCAL}"
    adb_cmd shell "rm -f '${SMOKE_EPUB_DEV}' /sdcard/r170_smoke_ui.xml /sdcard/kindle/*R170_Smoke_Ephemeral_Book*" >/dev/null 2>&1 || true
}
trap cleanup EXIT

make_smoke_epub() {
    python3 - "${SMOKE_EPUB_LOCAL}" <<'PY'
import sys, zipfile
out_path = sys.argv[1]
with zipfile.ZipFile(out_path, "w") as z:
    z.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
    z.writestr(
        "META-INF/container.xml",
        '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
        '<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>',
    )
    z.writestr(
        "OEBPS/content.opf",
        '<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="id">'
        '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
        '<dc:title>R170 Smoke Ephemeral Book</dc:title><dc:creator>Azath QA</dc:creator>'
        '<dc:language>en</dc:language><dc:identifier id="id">r170-smoke-ephemeral</dc:identifier></metadata>'
        '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>'
        '<spine><itemref idref="c1"/></spine></package>',
    )
    z.writestr(
        "OEBPS/c1.xhtml",
        '<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body>'
        '<h1>Chapter 1</h1>'
        '<p>Smoke harness verification paragraph one. The quick brown fox jumps over the lazy dog.</p>'
        '<p>Smoke harness verification paragraph two. Reading inside StandAloneBookReaderActivity for sixty seconds.</p>'
        '</body></html>',
    )
PY
}

dump_ui_local() {
    local local_xml="/tmp/r170_smoke_ui_$$.xml"
    local attempt
    for attempt in 1 2; do
        if adb_cmd shell "uiautomator dump /sdcard/r170_smoke_ui.xml >/dev/null 2>&1"; then
            if adb_cmd pull /sdcard/r170_smoke_ui.xml "${local_xml}" >/dev/null 2>&1; then
                echo "${local_xml}"
                return 0
            fi
        fi
        sleep 1
    done
    return 1
}

find_center_by_text() {
    local xml_file="$1"
    shift
    python3 - "${xml_file}" "$@" <<'PY'
import re, sys, xml.etree.ElementTree as ET
xml_path = sys.argv[1]
targets = sys.argv[2:]
tree = ET.parse(xml_path)
for node in tree.getroot().iter("node"):
    txt = (node.attrib.get("text") or "").strip()
    desc = (node.attrib.get("content-desc") or "").strip()
    for t in targets:
        if txt == t or desc == t or (t.startswith("~") and t[1:] in txt):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                print(f"{txt}\t{(x1+x2)//2}\t{(y1+y2)//2}")
                sys.exit(0)
sys.exit(1)
PY
}

tap_text() {
    local target="$1"
    local xml
    xml="$(dump_ui_local)" || return 1
    local hit
    hit="$(find_center_by_text "${xml}" "${target}" || true)"
    rm -f "${xml}"
    if [[ -z "${hit}" ]]; then
        return 1
    fi
    local x y
    x="$(echo "${hit}" | cut -f2)"
    y="$(echo "${hit}" | cut -f3)"
    adb_cmd shell "input tap ${x} ${y}"
    return 0
}

has_native_crash() {
    adb_cmd logcat -d -v time 2>/dev/null | grep -qE "Fatal signal (4|6|7|11)|SIGSEGV|SIGBUS|SIGILL|SIGABRT.*${PKG}" && return 0
    return 1
}

is_alive() {
    local pid
    pid="$(adb_cmd shell "pidof ${PKG}" 2>/dev/null | tr -d '\r\n ')"
    [[ -n "${pid}" ]]
}

current_focus() {
    adb_cmd shell "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'" 2>/dev/null | tr -d '\r'
}

wait_for_reader() {
    local max_s="$1"
    local elapsed=0
    while (( elapsed < max_s )); do
        if current_focus | grep -q "StandAloneBookReaderActivity"; then
            return 0
        fi
        sleep 1
        elapsed=$((elapsed + 1))
    done
    return 1
}

mkdir -p "$(dirname "${OUT_TSV}")"
make_smoke_epub
adb_cmd push "${SMOKE_EPUB_LOCAL}" "${SMOKE_EPUB_DEV}" >/dev/null

printf "run_idx\telapsed_s\tcold_launch\ttheme_hotswap\topen_book_return\timport_epub\tread_60s\tnative_crash\toverall\tnotes\n" > "${OUT_TSV}"

total_pass=0
total_native_crash=0

for run_idx in $(seq 1 "${N_RUNS}"); do
    run_start=$(date +%s)
    s_cold="FAIL"
    s_theme="FAIL"
    s_open="FAIL"
    s_import="FAIL"
    s_read="FAIL"
    native_crash=0
    notes=""

    adb_cmd shell "am force-stop ${PKG}; rm -f /sdcard/kindle/*R170_Smoke_Ephemeral_Book*" >/dev/null 2>&1 || true
    adb_cmd logcat -c >/dev/null 2>&1 || true
    sleep 1

    # 1. Cold launch + reconcile check
    adb_cmd shell "monkey -p ${PKG} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1" || true
    sleep 8
    if is_alive && ! has_native_crash; then
        if current_focus | grep -q "StandAloneBookReaderActivity"; then
            adb_cmd shell "input keyevent KEYCODE_BACK"
            sleep 2
        fi
        if is_alive && ! has_native_crash; then
            s_cold="PASS"
        else
            s_cold="NATIVE_CRASH"
            native_crash=1
            notes="crashed_during_cold_launch"
        fi
    else
        if has_native_crash || ! is_alive; then
            s_cold="NATIVE_CRASH"
            native_crash=1
            notes="crashed_during_cold_launch"
        fi
    fi

    # 2. Theme hot-swap (Granite <-> Limestone -> Granite)
    if [[ "${native_crash}" -eq 0 ]]; then
        if tap_text "More"; then
            sleep 2
            xml1="$(dump_ui_local || true)"
            pill_info=""
            if [[ -n "${xml1}" ]]; then
                pill_info="$(find_center_by_text "${xml1}" "Granite" "Limestone" || true)"
                rm -f "${xml1}"
            fi
            if [[ -n "${pill_info}" ]]; then
                t_before="$(echo "${pill_info}" | cut -f1)"
                tx="$(echo "${pill_info}" | cut -f2)"
                ty="$(echo "${pill_info}" | cut -f3)"
                expected_mid="Limestone"
                [[ "${t_before}" == "Limestone" ]] && expected_mid="Granite"
                adb_cmd shell "input tap ${tx} ${ty}"
                sleep 2
                xml2="$(dump_ui_local || true)"
                pill2=""
                if [[ -n "${xml2}" ]]; then
                    pill2="$(find_center_by_text "${xml2}" "${expected_mid}" || true)"
                    rm -f "${xml2}"
                fi
                adb_cmd shell "input tap ${tx} ${ty}"
                sleep 2
                if [[ -n "${pill2}" ]] && is_alive && ! has_native_crash; then
                    s_theme="PASS"
                elif has_native_crash || ! is_alive; then
                    s_theme="NATIVE_CRASH"
                    native_crash=1
                    notes="crashed_during_theme_hotswap"
                else
                    notes="${notes:+$notes;}theme_toggle_verify_failed"
                fi
            else
                notes="${notes:+$notes;}theme_pill_not_found"
            fi
        else
            notes="${notes:+$notes;}more_tab_not_found"
        fi
    fi

    # 3. Open book + return
    if [[ "${native_crash}" -eq 0 ]]; then
        tap_text "Home" || tap_text "Library" || true
        sleep 2
        if tap_text "~Pride and Prejudice" || tap_text "~Alice"; then
            if wait_for_reader 12; then
                sleep 2
                adb_cmd shell "input keyevent KEYCODE_BACK"
                sleep 2
                if is_alive && ! has_native_crash; then
                    s_open="PASS"
                else
                    s_open="NATIVE_CRASH"
                    native_crash=1
                    notes="crashed_on_book_return"
                fi
            elif has_native_crash || ! is_alive; then
                s_open="NATIVE_CRASH"
                native_crash=1
                notes="crashed_opening_book"
            else
                notes="${notes:+$notes;}reader_focus_timeout"
            fi
        else
            notes="${notes:+$notes;}book_card_not_found"
        fi
    fi

    # 4. Import ephemeral EPUB
    if [[ "${native_crash}" -eq 0 ]]; then
        adb_cmd shell "am start -W -n ${PKG}/com.amazon.kindle.epub.ingest.ExternalEpubActivity -a android.intent.action.VIEW -d file://${SMOKE_EPUB_DEV} -t application/epub+zip >/dev/null 2>&1" || true
        import_tapped=0
        for _attempt in 1 2 3 4 5; do
            sleep 2
            if has_native_crash || ! is_alive; then
                break
            fi
            if tap_text "Open Once (Don't Add)" || tap_text "Add to Library & Read"; then
                import_tapped=1
                break
            fi
        done
        if [[ "${import_tapped}" -eq 1 ]]; then
            if wait_for_reader 20; then
                s_import="PASS"
            elif has_native_crash || ! is_alive; then
                s_import="NATIVE_CRASH"
                native_crash=1
                notes="crashed_during_import"
            else
                notes="${notes:+$notes;}import_reader_timeout"
            fi
        elif has_native_crash || ! is_alive; then
            s_import="NATIVE_CRASH"
            native_crash=1
            notes="crashed_opening_import_dialog"
        else
            notes="${notes:+$notes;}import_dialog_button_not_found"
        fi
    fi

    # 5. Read inside StandAloneBookReaderActivity for 60s (total >= 90s)
    if [[ "${native_crash}" -eq 0 && "${s_import}" == "PASS" ]]; then
        sleep 20
        adb_cmd shell "input tap 900 1200" || true
        sleep 20
        adb_cmd shell "input tap 900 1200" || true
        sleep 20
        now_s=$(date +%s)
        elapsed_so_far=$((now_s - run_start))
        if (( elapsed_so_far < 90 )); then
            sleep $((90 - elapsed_so_far))
        fi
        if is_alive && ! has_native_crash && current_focus | grep -q "StandAloneBookReaderActivity"; then
            s_read="PASS"
        elif has_native_crash || ! is_alive; then
            s_read="NATIVE_CRASH"
            native_crash=1
            notes="crashed_during_60s_read"
        else
            notes="${notes:+$notes;}left_reader_unexpectedly"
        fi
    fi

    run_end=$(date +%s)
    elapsed_s=$((run_end - run_start))
    overall="FAIL"
    if [[ "${native_crash}" -eq 1 ]]; then
        overall="NATIVE_CRASH"
        total_native_crash=$((total_native_crash + 1))
    elif [[ "${s_cold}" == "PASS" && "${s_theme}" == "PASS" && "${s_open}" == "PASS" && "${s_import}" == "PASS" && "${s_read}" == "PASS" ]]; then
        overall="PASS"
        total_pass=$((total_pass + 1))
    fi

    [[ -z "${notes}" ]] && notes="ok"
    printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n" \
        "${run_idx}" "${elapsed_s}" "${s_cold}" "${s_theme}" "${s_open}" "${s_import}" "${s_read}" "${native_crash}" "${overall}" "${notes}" >> "${OUT_TSV}"
    echo "[r170/m30_smoke] run=${run_idx}/${N_RUNS} elapsed=${elapsed_s}s overall=${overall} native_crash=${native_crash} notes=${notes}"
done

adb_cmd shell "am force-stop ${PKG}" >/dev/null 2>&1 || true
echo "[r170/m30_smoke] DONE: pass=${total_pass}/${N_RUNS} native_crash=${total_native_crash}/${N_RUNS} tsv=${OUT_TSV}"
if [[ "${total_pass}" -ne "${N_RUNS}" ]]; then
    exit 1
fi
