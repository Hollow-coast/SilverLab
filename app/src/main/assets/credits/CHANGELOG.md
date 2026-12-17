# SilverLab data credits — CHANGELOG

## v3.6 (dataset expansion, 2026-12-17)

### Added — Fotufilm film profiles (CC BY-SA 4.0)
- Expanded from 9 to 20 sampled `SLFP` profiles from the same Fotufilm revision.
- Added: `ektar100`, `pro400h`, `velvia50`, `provia100f`, `delta3200`,
  `ultramax400`, `kodachrome64`, `vision250d`, `fp4plus125`, `tmax100`, `superia200`.
- `ektar100`, `ultramax400` and `superia200` had mismatched source sample counts
  (483 vs 490); shorter curves were linearly resampled in logExposure before encoding.
- `cinestill400d` remains analytic-only: the source has no sampled curves.

### Added — spektrafilm / Pocket Spektra paper LUT pairs (CC BY-SA 4.0)
- Expanded from 3 to 6 `SLL1` paper pairs:
  `fujifilm_crystal_archive_typeii`, `kodak_supra_endura`, `kodak_ultra_endura`.
- Added matching `ScannerProfile` entries and updated `KNOWN_ASSETS`/manifests.

### Notes
- MIT and CC BY-SA 4.0 attribution strings remain strictly separated.
- No new source code from upstream projects was copied.

## v3.5 (versionCode 35, 2026-12-15)

### Added — Spectral Film LUT Output 3D LUTs (MIT License, Jan Lohse)
- Added 7 MIT-licensed `_sl` 33³ sRGB-in/sRGB-out Output 3D LUTs imported from
  `Norton0924/OpenSourceLuts` (derived from `JanLohse/spectral_film_lut`):
  `olut_P09_sl` (Portra 400), `olut_P06_sl` (Portra 160), `olut_D17_sl` (Gold 200),
  `olut_D12_sl` (Superia X-TRA 400), `olut_C13_sl` (Vision3 500T),
  `olut_S11_sl` (Ektachrome 100D), `olut_B18_sl` (Tri-X 400).
- Converted `LUT1` uint16 LE payloads to `SL_LUT3D` v1 (`assets/outputluts/*.sl3d`) with SHA-256 verification.
- Added `SPECTRAL_FILM_LUT_LICENSE.txt` (MIT) and `SPECTRAL_FILM_LUT_ATTRIBUTION.txt`.

### Added — spektrafilm-derived Output 3D LUTs & 7-EV Latent Spectral/Grain Tables (CC BY-SA 4.0)
- Added 4 CC BY-SA 4.0 `_sk` 33³ Output 3D LUTs (`olut_P09_sk`, `olut_P06_sk`,
  `olut_D12_sk`, `olut_C13_sk`) from `Norton0924/OpenSourceLuts`.
- Added 3 multi-exposure (7 EV: `-4..+2`) spectral + `9³×7×9` dye-grain tables converted from
  `relaxer12/latent-spectral-tables`: `portrait400` (Portra 400), `portrait160` (Portra 160),
  `cinema800t` (Vision3 500T / CineStill 800T) in `assets/latentprofiles/*.bin`.
- Transposed red-slowest axis ordering to red-fastest for OpenGL ES 3.0 `sampler3D`.
- Added `LATENT_TABLES_ATTRIBUTION.txt`.

### Added — Offline Tools & Calibration Notes
- `tools/cube_to_silverlab_lut.py`, `tools/opensourceluts_import.py`, `tools/latent_tables_import.py`.
- `docs/scanner_calibration_notes.md` (Status M / crosstalk / Endura methodology synthesis from DiVERE-Negative MIT & NegICC methodology only; no GPL code copied).

### Not included
- `_rt` (RawTherapee made-by-eye looks) — excluded as non-physically calibrated.
- GPL code from `negicc` or `Spektrafilm-android` — excluded due to license incompatibility.
- Remaining 9 stocks from `latent-spectral-tables` and other `_sl`/`_sk` variants to keep APK size compact (~10 MB total).

## v3.4 (versionCode 34, 2026-12-15)

### Added — Fotufilm film profile data (CC BY-SA 4.0)
- Added 9 sampled film profiles converted from Fotufilm Engine
  (revision `b0fd4cfda58a5eb53917c954c5d519d798e938ce`):
  `portra400`, `gold200`, `trix400`, `hp5plus400`, `vision500t`, `cinestill800t`,
  `ektachromee100`, `superia400`, `acros100`.
- Created `tools/fotufilm_to_silverlab.py` (offline converter to `SLFP` v1 binary)
  and `app/src/main/assets/filmprofiles/*.slfp` + `manifest.json`.
- Portra 160 intentionally not converted (no matching Fotufilm profile).

### Added — spektrafilm LUT data (CC BY-SA 4.0)
- Added 3 paper/output LUT pairs converted from the Pocket Spektra experimental 4 APK:
  `kodak_endura_premier`, `kodak_2383`, `kodak_portra_endura`.
- Created `tools/sflut_probe.py` (SFL2 probe, `.cube` export, `SLL1` v1 converter)
  and `app/src/main/assets/paperluts/*.sllut` + `manifest.json`.
- `filmcurves.bin` (SFC1) was probed and described only; it is not included at runtime.

### Not included
- `__arctic`, `__hanatos2026`, `__mallett` LUT variants (spectral reconstruction
  variants, not lab calibration).
- Remaining 257 LUT files (A_*, B_*, other C1/C2 combinations, SCAN_*).
- No Swift, Halide or spektrafilm source code was copied into the app.
