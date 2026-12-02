# Round 170 Task 4: Image Survival & `245 MB` -> `196 MB` KFX Root-Cause Audit

## Root Cause (Verified in `kfx_converter` Source)
- In Round 169, `r169_t8_245mb.epub` (`256,878,030` bytes) contained 5 × `51,375,000` byte JPEGs (`img0.jpg`..`img4.jpg`: `1x1` baseline JPEG + trailing `0x00` padding after `0xFFD9`).
- `EpubReader` loaded all 5 into `BookIR::resources` with zero content deduplication; none were dropped.
- `ir.resolve_cover_resource_id()` (`kfx_converter/src/ir.rs:629`, Rule 2 / first image block in section 1) selected `img0.jpg` as `cover_id`.
- `KfxPackager::build_resources()` (`kfx_converter/src/packager/resources.rs:55-94`) ran `CoverOptimizer::optimize_cover_image(&asset.data, 2560)` (`kfx_converter/src/enhancements/cover.rs:120-139`) on `img0.jpg` (`is_cover_res == true`), which decoded and re-encoded the `1x1` image with `JpegEncoder` -> `629` bytes (`-51,374,371` bytes of trailing padding stripped).
- Meanwhile `img1.jpg`..`img4.jpg` (`is_cover_res == false`) ran `CoverOptimizer::optimize_content_image(&asset.data, 2560)` (`kfx_converter/src/enhancements/cover.rs:74-82`), hitting the `w <= max_dim && h <= max_dim` zero-cost bypass and returning `asset.data` raw (`4 × 51,375,000 = 205,500,000` bytes + `~5,033` bytes KFX overhead = `205,505,033` bytes / ~196 MiB). All 5 `$417` (`bcRawMedia`) entities survived.

## Regression Test Added
- Added `test_r170_t4_five_distinct_referenced_images_survive` in `kfx_converter/src/packager/tests.rs` (cover + 5 distinct 16x16 JPEGs referenced in `Section` blocks, asserting 6 `$164` `external_resource` entities, 6 `$417` `bcRawMedia` entities, and all 5 distinct content payloads preserved verbatim).
- Verified via `cargo test --manifest-path kfx_converter/Cargo.toml`: `165` lib + `13` cli + `16` container_boundary + `8` pipeline + `9` sync_sanitize = `211 passed, 0 failed`.
