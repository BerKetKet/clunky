---
round: 170
branch: round-170-workflow
commit_range: 5374dc2..round-170-workflow
status_table:
  - task: "Task 1 (r170/t1): NFD diacritic normalization in MetadataEnricher"
    status: PASS
    verification: independently verified from clean clone 56641dd
  - task: "Task 2 (r170/t2): Interleaved 30-run crash study & 95% Wilson CIs"
    status: PASS
    verification: self-verified
  - task: "Task 3 (r170/t3): Native-crash Resume card & mid-read position persistence"
    status: PASS
    verification: self-verified (unit tests independently verified from clean clone 56641dd)
  - task: "Task 4 (r170/t4): Multi-image KFX survival audit & Rust regression test"
    status: PASS
    verification: self-verified
  - task: "Task 5 (r170/t5): Scripted 5x90s M30 smoke harness (scripts/m30_smoke.sh)"
    status: PARTIAL
    verification: independently verified from clean clone 56641dd (4/5 PASS, 0/5 NATIVE_CRASH, 1/5 FAIL import_reader_timeout)
  - task: "Task 6 (r170/t6): Deterministic 9-EPUB fixtures, M30 snapshot/restore & --qa build"
    status: PASS
    verification: self-verified
  - task: "Task 7 (r170/t7): GitHub Actions unit-test CI & android.jar auto-discovery"
    status: PASS
    verification: independently verified from clean clone 56641dd
  - task: "Task 8 (r170/t8): AGENTS.md, CHANGELOG.md, docs/INVARIANTS.md, docs/NOTES_ARCHIVE.md"
    status: PASS
    verification: self-verified
  - task: "Task 9 (r170/t9): Clean-clone verification & ROUND_170_REPORT.md"
    status: PASS
    verification: independently verified from clean clone 56641dd
  - task: "Task 10 (r170/t10): Open PR into master & closeout zip"
    status: PASS
    verification: self-verified (PR #1 opened at https://github.com/BerKetKet/clunky/pull/1)
---

# Round 170 Verification Report — Evidence Quality, Resilience & Workflow

## Architecture & Safety Invariants
All mandatory device, package, native-library, and cover-architecture invariants (including the verbatim cover-architecture directive) are maintained in [docs/INVARIANTS.md](../docs/INVARIANTS.md). Stock `com.amazon.kindle` (`8.160.1.0(2.0.124621.0)`, `lastUpdateTime=2026-11-19 21:59:23`) remained strictly untouched and read-only throughout Round 170.

## Summary of Implemented Work & Verification

### Task 1 (`r170/t1:`, `b6f7708`) — NFD Diacritic Normalization
- Added `stripDiacritics` (`Normalizer.Form.NFD` + `\p{M}+`) before ASCII folding in `MetadataEnricher.normalizeTitle` and `MetadataEnricher.normalizeAuthorKey`, plus `testRound170Task1DiacriticsAndNonLatin()`.
- `./scripts/run_unit_tests.sh`: `AzathUnitTests: passed=237 failed=0 total=237` — **independently verified from clean clone `56641dd`**.

### Task 2 (`r170/t2:`, `cc3e464`) — Interleaved 30-Run Crash Study & Wilson 95% CIs
- Executed 6 round-robin cycles (`30 x 120s`) on M30 (`32001776e8e82623`); raw output in [data/r170_crash_study.tsv](data/r170_crash_study.tsv) (**self-verified**):
  - `v19_default`: `3/12` deaths (`25.0%`, 95% Wilson CI `[8.9%, 53.2%]`).
  - `stock_idle`: `0/12` deaths (`0.0%`, 95% Wilson CI `[0.0%, 24.2%]`).
  - `v19_no_enrich`: `2/6` deaths (`33.3%`, 95% Wilson CI `[9.7%, 70.0%]`).
  - Combined Azath `v19.0`: `5/18` (`27.8%`, 95% Wilson CI `[12.5%, 50.9%]`).
- Updated [ROUND_168_REPORT.md](ROUND_168_REPORT.md) and [ROUND_169_REPORT.md](ROUND_169_REPORT.md) to describe the stock native crash on `Thread-20`/`Thread-21` as **characterized, unresolved, about 25% of cold starts**.

### Task 3 (`r170/t3:`, `79a4abe`) — Crash Recovery & Position Persistence
- Added `ApplicationExitInfo` (`REASON_CRASH_NATIVE` within `300_000L` ms) check in `AzathLibrarySync.java`, wired `ExternalEpubActivity.launchKfxReader`, and added a top `Resume <title>` card in `FolioMoreView.java`.
- Mid-read abrupt kill persistence (`am force-stop com.azath.reader` on "Pride and Prejudice"): `Page 17 of 453 • 1%` before and after reopen (`0` pages behind) — **self-verified**.
- Live `run-as com.azath.reader kill -11` (`SIGSEGV`) on the `--qa` build logged `Detected recent native crash ... offering Resume for "R170 Smoke Ephemeral Book"` and displayed `Resume R170 Smoke Ephemeral Book` in `More` — **self-verified**.

### Task 4 (`r170/t4:`, `5c194a2`) — Multi-Image KFX Survival Audit & Regression Test
- Verified in `kfx_converter` source (see [data/r170_t4_image_audit.md](data/r170_t4_image_audit.md)): `resolve_cover_resource_id()` (`ir.rs:629`) selected `img0.jpg`, `optimize_cover_image()` (`cover.rs:120-139`) stripped `51,374,371` bytes of trailing padding down to `629` bytes, and `optimize_content_image()` (`cover.rs:74-82`) bypassed `img1.jpg`..`img4.jpg` raw (`4 x 51,375,000` bytes). All 5 `$417` entities survived.
- Added `test_r170_t4_five_distinct_referenced_images_survive` in `kfx_converter/src/packager/tests.rs`; `cargo test --manifest-path kfx_converter/Cargo.toml` passed `211/211` (`165` lib + `13` cli + `16` container_boundary + `8` pipeline + `9` sync_sanitize) — **self-verified**.

### Task 5 & Task 9 (`r170/t5:`, `c7d8fa9`) — Scripted 5x90s M30 Smoke Harness
- Created [scripts/m30_smoke.sh](../scripts/m30_smoke.sh) (`N=5` cold starts, 90s flow per start, no silent retries on crash).
- Repo-working-tree run ([data/r170_m30_smoke.tsv](data/r170_m30_smoke.tsv)): `4/5 PASS`, `0/5 NATIVE_CRASH`, `1/5 FAIL` (`run 4: import_dialog_button_not_found`) — **self-verified**.
- Clean-clone run from `/tmp/clunky_clean_r170` (`56641dd`): `4/5 PASS`, `0/5 NATIVE_CRASH`, `1/5 FAIL` (`run 1: import_reader_timeout` after `20s` wait; `runs 2–5` passed in `103s–104s`) — **independently verified from clean clone `56641dd`**.

### Task 6 (`r170/t6:`, `0cdd7e0`) — Deterministic Fixtures, Snapshot/Restore, & `--qa` Build
- Created [tests/fixtures/make_fixtures.py](../tests/fixtures/make_fixtures.py) generating 9 deterministic EPUBs (`diff -u` on SHA256 outputs across two runs exited `0`) — **self-verified**.
- Created [scripts/m30_snapshot.sh](../scripts/m30_snapshot.sh) and [scripts/m30_restore.sh](../scripts/m30_restore.sh) (`253` files + `has_app_data=1` via `run-as` on `--qa`) and added `--qa` (`android:debuggable="true"` staged to gitignored `07_APK_EPUB_INGESTION_MOD/qa/azath_qa/`) to `rebuild_fast.sh` — **self-verified**.

### Task 7 (`r170/t7:`, `246aa3a`) & Task 8 (`r170/t8:`, `56641dd`) — CI & Docs
- Added [.github/workflows/unit-tests.yml](../.github/workflows/unit-tests.yml) and generalized `android.jar` lookup in [scripts/run_unit_tests.sh](../scripts/run_unit_tests.sh) (`237/237` passed — **independently verified from clean clone `56641dd`**).
- Created [AGENTS.md](../AGENTS.md) (`28` lines), [CHANGELOG.md](../CHANGELOG.md), and [docs/INVARIANTS.md](../docs/INVARIANTS.md), and moved `NOTES.md` to [docs/NOTES_ARCHIVE.md](../docs/NOTES_ARCHIVE.md) — **self-verified**.

### Task 10 (`r170/t10:`) — Pull Request & Closeout Package
- Opened unmerged PR `#1` into `master`: https://github.com/BerKetKet/clunky/pull/1 — **self-verified**.
