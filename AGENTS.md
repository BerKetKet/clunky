# AGENTS.md — Azath / Clunky Working Guide

## Repository Layout
- `07_APK_EPUB_INGESTION_MOD/mod_src/real/`: Canonical Azath Java source (`com.azath.reader`).
- `07_APK_EPUB_INGESTION_MOD/mod_src/stubs/`: Compile-time Kindle & Android stubs for offline `javac` unit tests.
- `07_APK_EPUB_INGESTION_MOD/tests/AzathUnitTests.java`: Host JVM unit test suite (`./scripts/run_unit_tests.sh`).
- `07_APK_EPUB_INGESTION_MOD/tools/rebuild_fast.sh`: Fast dex/res rebuild & M30 deploy (`--qa` for debuggable QA build).
- `kfx_converter/`: Native Rust EPUB-to-KFX converter (`libkfxconv.so`, `cargo test --manifest-path kfx_converter/Cargo.toml`).
- `scripts/`: `run_unit_tests.sh`, `m30_smoke.sh`, `m30_snapshot.sh`, `m30_restore.sh`, `diagnose_native_crash.sh`.
- `tests/fixtures/make_fixtures.py`: Deterministic 9-EPUB fixture generator.
- `docs/INVARIANTS.md`: Mandatory safety, device, and cover-architecture invariants (read before modifying ingestion/reader/UI).
- `docs/NOTES_ARCHIVE.md`: Historical round notes (moved from `NOTES.md`).
- `reports/`: Per-round verification reports and raw TSV/JSON evidence under `reports/data/`.

## Essential Commands
```bash
./scripts/run_unit_tests.sh
cargo test --manifest-path kfx_converter/Cargo.toml
python3 tests/fixtures/make_fixtures.py --out-dir /tmp/azath_fixtures
bash 07_APK_EPUB_INGESTION_MOD/tools/rebuild_fast.sh
bash 07_APK_EPUB_INGESTION_MOD/tools/rebuild_fast.sh --qa
./scripts/m30_smoke.sh
```

## Non-Negotiable Rules
1. Follow `docs/INVARIANTS.md` (stock `com.amazon.kindle` read-only, stock `.so` untouched, no `su 0` on M30, cover displayed in dedicated UI cover view outside reflowable spine).
2. Report only directly observed outputs (`PASS`, `PARTIAL`, `FAIL`); never silently retry a crashed smoke run.
3. One focused commit per task; never commit APKs, `.idsig`, tokens, or device backups.
