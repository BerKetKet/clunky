# Azath / Clunky Architectural & Safety Invariants

## Target & Package Invariants
- **Mod package**: `com.azath.reader` (`v19.0 KFX`), canonical Java source tree at `07_APK_EPUB_INGESTION_MOD/mod_src/real/` and compile-time stubs at `07_APK_EPUB_INGESTION_MOD/mod_src/stubs/`.
- **Legacy namespaces**: Zero `ct.reader` references or artifacts.
- **Stock reference app**: `com.amazon.kindle` (`8.160.1.0(2.0.124621.0)`, `lastUpdateTime=2026-11-19 21:59:23`) is strictly read-only and never modified, uninstalled, or overwritten.
- **Stock native libraries**: Never modify or replace stock `.so` files (including `libKindleAndroidNativeBundlerJNI.so`, `BuildId: ba7121ff131750b4cacf2bdfcfc1562a0efb8a20`).
- **Physical test device**: Samsung Galaxy M30 (`32001776e8e82623`, TrebleDroid Android 13 GSI `arm64-v8a`). Never run `su 0` on M30 (hangs on Superuser prompt).
- **Characterized background crash**: Stock native crash on `Thread-20`/`Thread-21` (~40s after cold launch) is characterized, unresolved, and occurs on about 25% of cold starts (`3/12` in `v19_default`, 95% Wilson CI `[8.9%, 53.2%]`).

## Mandatory Cover Architecture Directive
> "The approach to display the cover as part of the book is a mistake. The correct path to approach the cover to render properly reliably is the following: when parsing the EPUB for the first time and converting it, remove the cover page from the reflowable spine and take the image for the cover. It is then processed separately and kept in its own class/structure and inserted when displaying the book separately (as a dedicated UI cover view) rather than as a reflowable spine page."

## Build & Verification Invariants
- Never stage `--qa` (`android:debuggable="true"`) APKs into `07_APK_EPUB_INGESTION_MOD/release/`; QA builds go exclusively to `07_APK_EPUB_INGESTION_MOD/qa/azath_qa/` (gitignored).
- Re-run `./scripts/run_unit_tests.sh` after any Java edit and `cargo test --manifest-path kfx_converter/Cargo.toml` after any Rust edit.
