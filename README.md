<div align="center">

<img src="docs/assets/logo.svg" width="112" height="112" alt="SilverLab Logo" />

# SilverLab

**Analog Film Camera & Pocket Darkroom for Android & iOS**

[![Release](https://img.shields.io/badge/release-v0.40.1--beta-E88D4F?style=for-the-badge)](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#device-compatibility)
[![iOS](https://img.shields.io/badge/iOS-17%2B%20(Swift%20%2B%20Metal)-000000?style=for-the-badge&logo=apple&logoColor=white)](#ios-port-swift--metal)
[![GPU](https://img.shields.io/badge/GPU-Vulkan%201.1%20%2F%20GLES%203.0%20%2F%20Metal-5586A4?style=for-the-badge&logo=vulkan&logoColor=white)](#processing-pipeline)
[![Tests](https://img.shields.io/badge/unit%20tests-108%20passing-26F7C7?style=for-the-badge)](#building-from-source)
[![License](https://img.shields.io/badge/code-MIT-blue?style=for-the-badge)](LICENSE)

<p>
  <a href="https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1">
    <img src="https://img.shields.io/badge/⬇%20DOWNLOAD%20SILVERLAB%20(APK%20%2F%20IPA)-E88D4F?style=for-the-badge&logo=android&logoColor=141418" height="42" alt="Download SilverLab APK / IPA" />
  </a>
</p>

<p>
  <b>🇺🇸 English</b> &nbsp;|&nbsp; <a href="README_RU.md">🇷🇺 Русский</a>
</p>

<p>
  <a href="#screenshots">Screenshots</a> •
  <a href="#sample-photos">Samples</a> •
  <a href="#processing-pipeline">Pipeline</a> •
  <a href="#features">Features</a> •
  <a href="#project-structure">Structure</a> •
  <a href="#tools--data-pipeline">Tools</a> •
  <a href="#device-compatibility">Compatibility</a> •
  <a href="#building-from-source">Build</a> •
  <a href="#licenses--attribution">Licenses</a>
</p>

</div>

---

Standard smartphone cameras run aggressive automatic denoising, sharpening, and tone mapping before saving an 8-bit JPEG, and typical film apps only apply a color overlay on top of that finished picture. **SilverLab** bypasses the phone's built-in ISP processing, reads linear 10–16-bit Bayer `RAW_SENSOR` data straight from the camera sensor, and develops it on the GPU (**Vulkan 1.1 Compute / OpenGL ES 3.0** on Android, **Apple Metal** on iOS) using a physical model of analog silver-halide film.

**How the pipeline works:**
1. **Linear RAW capture:** locks white balance to the loaded film's native balance (`5500 K` daylight / `3200 K` tungsten), meters exposure from the film's ISO rating with fixed RAW headroom and a `1/15 s` handheld floor, then captures a single `RAW_SENSOR` frame — or aligns and merges up to 6 rapid Bayer frames (`Burst 6×`, 3-level pyramid + Tukey outlier rejection) — into a 16-bit Adobe DNG. Dual-illuminant `ColorMatrix1/2` and `ForwardMatrix1/2` are interpolated by scene CCT (`StdA 2856 K ↔ D65 6504 K`).
2. **Emulsion & optical physics:** applies normalized `LensShadingMap` correction, 10-band spectral reconstruction (`410–680 nm`), **2D Radix-2 FFT physical halation** (multi-scale substrate scattering around bright light sources), sampled datasheet H&D characteristic curves, **3D Boolean Poisson silver-halide grain**, and a C-41 orange coupler-unmix matrix directly inside the negative's optical density.
3. **Lab scanning & printing:** inverts the virtual negative through a chosen scanner or calibrated paper profile (*Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier, Kodak Portra Endura, Kodak 2383, Ilford Multigrade FB*), optional `33³` tetrahedral output LUTs or 7-EV latent tables, and exports a JPEG with EXIF (optionally with film watermark and 35 mm date stamp) or an Android 14+ **Ultra HDR (`Gainmap`)** photo.

Shoot through a minimalist live film viewfinder with optical zoom pills and collapsible controls, collect shots in 36-frame virtual rolls, compare **RAW vs. Film** with the `A│B` split curtain at up to `16×` zoom in the darkroom, or import DNG files from any other camera to develop offline.

> [!NOTE]
> SilverLab is open-source and currently in active development (**v0.40.1 beta**). Ready-to-install builds for Android (`.apk`) and iOS (`.ipa`) are attached to the [v0.40.1 Release](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## Screenshots

<div align="center">
<table>
  <tr>
    <td align="center" width="20%">
      <img src="docs/screenshots/01_viewfinder.jpg" width="165" alt="Live Film Viewfinder" /><br />
      <sub><b>Live Viewfinder</b><br />CineStill 800T, zoom pills, focal bubble</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/02_shooting_menu.jpg" width="165" alt="Shooting Quick Menu" /><br />
      <sub><b>Shooting Quick Menu</b><br />Film-locked plate, live shutter, EV</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/03_darkroom_sliders.jpg" width="165" alt="Darkroom Sliders" /><br />
      <sub><b>Darkroom · Sliders</b><br />Exposure, scanner WB, push/pull, grain</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/04_darkroom_toggles.jpg" width="165" alt="Darkroom Export & Engine Switches" /><br />
      <sub><b>Darkroom · Switches</b><br />Ultra HDR, Vintage 35 mm, watermark, Vulkan</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/05_darkroom_recipes.jpg" width="165" alt="Darkroom Recipes" /><br />
      <sub><b>Darkroom · Recipes</b><br />Portra Daylight Lab, Night Neon 800</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="20%">
      <img src="docs/screenshots/06_grain_microscope.jpg" width="165" alt="3D Grain Microscope 4x" /><br />
      <sub><b>3D Grain Microscope (4×)</b><br />24 rays/HQ, pannable</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/07_hq3d_scanner.jpg" width="165" alt="HQ 3D Vulkan + Scanner" /><br />
      <sub><b>HQ 3D · 12.0B crystals</b><br />Scanner tab, Endura Premier</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/08_hq3d_film.jpg" width="165" alt="HQ 3D Vulkan 35.9B crystals" /><br />
      <sub><b>HQ 3D · 35.9B crystals</b><br />Burst 6× RAW, film tab</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/09_hq3d_recipes.jpg" width="165" alt="HQ 3D Vulkan 23.9B crystals" /><br />
      <sub><b>HQ 3D · 23.9B crystals</b><br />Portra Daylight Lab recipe</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/10_rolls_archive.jpg" width="165" alt="35mm Rolls & Contact Sheets" /><br />
      <sub><b>35 mm Rolls Archive</b><br />36-frame rolls, contact sheets</sub>
    </td>
  </tr>
</table>
</div>

---

## Sample Photos

Unedited exports developed directly on-device (OnePlus 13, Camera2 `RAW_SENSOR`, v0.40.1):

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/cinestill_800t_metro_halation.jpg" width="290" alt="CineStill 800T — Metro Escalator Halation" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Metro escalator lightboxes · warm halation</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/cinestill_800t_led_tube.jpg" width="290" alt="CineStill 800T — Red LED Tube" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Red LED tube in a dark room · halation glow</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/acros_100_ii_ilford_print.jpg" width="290" alt="Fujifilm Acros 100 II — Ilford Multigrade FB print" /><br />
      <sub><b>Acros 100 II · Ilford Multigrade FB</b><br />B&amp;W darkroom print profile</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/superia_400_frontier_lab.jpg" width="290" alt="Fujifilm Superia 400 — Lab Interior" /><br />
      <sub><b>Fujifilm Superia 400 · Frontier SP-3000</b><br />Fluorescent lab interior</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/superia_400_frontier_wreath.jpg" width="290" alt="Fujifilm Superia 400 — Tungsten Wall" /><br />
      <sub><b>Fujifilm Superia 400 · Frontier SP-3000</b><br />Tungsten wall, wreath &amp; door handle</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/gold_200_portra_endura_street.jpg" width="290" alt="Kodak Gold 200 — Street Stop" /><br />
      <sub><b>Kodak Gold 200 · Portra Endura LUT</b><br />Street stop seen from the bus</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_subway.jpg" width="290" alt="Kodak Portra 400 — Subway Light Strip" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Subway ceiling light strip · visible grain</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_dog_portrait.jpg" width="290" alt="Kodak Portra 400 — Dog Portrait" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Indoor dog portrait · warm lamp light</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_dog.jpg" width="290" alt="Kodak Portra 400 — Dog, Wider Frame" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Same roll, wider framing</sub>
    </td>
  </tr>
</table>
</div>

---

## Processing Pipeline

```mermaid
flowchart TD
    A["1. Capture · RAW_SENSOR (1× / Burst 6×) → 16-bit DNG<br/>Fixed film AWB · Film-ISO metering"]
    B["2. Linear RAW (RGBA16F)<br/>5×5 demosaic · LensShadingMap · CM1/2 + FM1/2 · 1/√N denoise"]
    C["3. Emulsion Physics (Vulkan FP16 / GLES)<br/>10-band spectral · 2D FFT halation · sampled H&D · 32–64-ray 3D AgX + DIR"]
    D["4. Print & Color<br/>C-41 coupler unmix · paper C1+C2 LUT · 33³ output LUT / 7-EV latent"]
    E["5. Export<br/>JPEG + EXIF · Watermark · Date stamp · Android 14+ Ultra HDR"]

    A --> B --> C --> D --> E
```

---

## Features

### Capture & Exposure
- **Pure Camera2 `RAW_SENSOR`:** disables `NOISE_REDUCTION_MODE` and `EDGE_MODE`, applies normalized `STATISTICS_LENS_SHADING_CORRECTION_MAP` during demosaicing, and converts to linear sRGB via dual-illuminant `ColorMatrix1/2` / `ForwardMatrix1/2` interpolation by CCT (`StdA 2856 K ↔ D65 6504 K`).
- **Film ISO Priority Metering:** no hidden post-capture auto-EV compensation (`autoEv = 0.00` always). Shutter speed is computed physically from the loaded film's native ISO (`100–800`) with `2.2×` RAW headroom (`+1.14 EV`) and a `1/15 s` handheld limit; sensor ISO is raised only in low light. Manual `Av/M` mode and the `EV` slider stay available.
- **Fixed Film AWB:** locks the camera white balance to `DAYLIGHT` (`5500 K`) for daylight stocks or `INCANDESCENT` (`3200 K`) for tungsten stocks (`CineStill 800T`, `Vision3 500T`) instead of floating auto-AWB.
- **Flat LiveView:** `TONEMAP_MODE_GAMMA_VALUE 2.2`, noise reduction and edge enhancement off, and the same `cos⁴` `uVintageLens` vignette as the darkroom shader.
- **Burst RAW 2.0 (`Burst 6×`):** aligns up to 6 Bayer frames with a 3-level pyramid (`±24 px step 8 → ±4 px step 4 → ±2 px step 2`, CFA-phase preserving), `3×3` median motion regularization, parallel Tukey/Cauchy merge with hard `> 3.5σ` ghost rejection, and archives the merged negative as **16-bit uncompressed Adobe DNG 1.4** (`DngWriter`).
- **DNG Import & 35 mm Roll Archive:** opens external DNGs (including Lossless JPEG SOF3 tiled/stripped files) and files captures into 36-frame virtual rolls.
- **Viewfinder & Controls (v0.40.1 layout):** unobstructed 3:4 liveview with a compact top bar — `[Film ▾]` selector, `[⌄]` quick shooting menu (film / peaking / histogram / `Av·M` toggles, `FILM LOCKED: ISO · K · process · format` plate, live shutter readout `1/60s · EV +0.0`), `[Burst 6× / 1× RAW]` toggle, `[⚙]` deep app settings — optical zoom pills (`0.7× / 1× / 3.3×`, calibrated from `SENSOR_INFO_PHYSICAL_SIZE`) with focal-length bubble, hardware **Volume Up/Down** shutter, bottom `DARKROOM` shortcut and `ROLLS` button with frame-counter badge (`03/36`), full **RU / EN** localization.
- **Deep App Settings (`⚙`):** language, guide, diagnostics & self-test, about/licenses, and global switches: Vulkan FP16, Vintage 35 mm lens, Ultra HDR, watermark strip, 35 mm date stamp.

### Emulsion, Optics & Output
- **Vulkan 1.1 Compute "Ultra Lab" (Android):** native C++/SPIR-V backend (`libsilverlab_vk.so`, dynamically loaded `libvulkan`, GLES 3.0 fallback) with 4 compute shaders in HQ mode:
  - **Module A — 2D Radix-2 FFT halation** (`fft_radix2.comp`, `halation_psf_mul.comp`, `512×512` PSF): narrow emulsion turbidity + medium base bounce + wide exponential-Lorentzian substrate tail (strongest in red), added pre-H&D.
  - **Modules B & C — 3D AgX grain + DIR** (`ultra_grain_dir.comp`): tiled 32–64 ray Sobol/R2 quasi-Monte-Carlo bi-modal crystals + `workgroupShared` DIR Eberhard developer exhaustion, written as `RGBA16F` zero-mean density modulation consumed by the emulsion fragment shader for 100% Preview/HQ parity.
  - **Full HQ emulsion pass** (`ultra_emulsion.comp`): self-contained tiled 32–64 ray pass combining FFT halation, DIR, 10-band spectral, sampled H&D, push/pull and scanner/paper inversion.
  - **Native FP16** (`VK_KHR_shader_float16_int8` / `RGBA16F`) with FP32 accumulators for `log10(E)` and ray sums; ray count adapts to `DeviceTier` and thermal status (`64 → 32 → 24`).
- **Sensitometry & Color:** 10-band smooth spectral reconstruction (`410–680 nm`, `SPECTRAL_MIX 0.50`) + C-41 orange coupler-unmix matrix (row sums `1.000`, damped to `0.82` near specular white); **9 sampled Fotufilm H&D profiles** (`SLFP`, C1 Hermite, 483–963 knots per channel); **3 calibrated paper LUT pairs `C1+C2`** (`SLL1`: Kodak Endura Premier, Kodak Portra Endura, Kodak 2383) with virtual enlarger CMY printer lights + paper base-fog compensation; **11 post-sRGB `33³` tetrahedral output LUTs** (`7 MIT` + `4 CC BY-SA`); **12 × 7-EV (`-4..+2 EV`) latent spectral & dye-grain tables** (`SLLT0001`).
- **Grain Synthesis:** 3D Boolean Poisson silver-halide model (Newson et al., IPOL 2017) in optical density with luminance-weighted chroma correlation; `PHYSICAL` default or `TABLE` mode via latent dye-grain matrices; film-gate selector (`35 mm`, `18×24`, `6×6`, `6×7`, `4×5`) scales crystal cells physically; micron-scale emulsion MTF (`6.5 µm` G / `13.5 µm` R / `28 µm` DIR diffusion).
- **Physical Push / Pull:** modifies tank contrast (`γ`), base fog (`Dmin`), `Dmax`, and crystal clumping with effective EI readout — never digital exposure gain.
- **Scanner / Paper Controls:** scanner auto-WB slider (`0 = film cast`, `1 = neutral`; default `0.38`, recipes `0.30–0.45`), scanner/paper grade contrast, halation base bounce, chroma noise clean, optical exposure bias.
- **Vintage 35 mm Lens Option:** optional `cos⁴(θ)` optical vignetting, field-curvature corner softness, and subtle lateral chromatic aberration.
- **Export:** JPEG with EXIF (`Software`, `ImageDescription`: stock | scanner | process) and optional film watermark strip / 35 mm quartz date stamp; **Ultra HDR (Android 14+)** writes ISO 21496-1 `Gainmap` JPEGs keeping shadows/midtones at `1.0×` SDR while highlights and halation extend into OLED headroom, with telemetry (`vkMs=fft+grain | uhdr=1`) in `EXIF UserComment`. Files are saved to `Pictures/SilverLab/` via MediaStore — no storage permissions required.

<details>
<summary><b>Bundled Film Stocks, Scanners & LUTs</b></summary>

- **10 Film Stocks:** Kodak Portra 400, Portra 160, Gold 200, Vision3 500T (5219, ECN-2), CineStill 800T (C-41, no remjet), Ektachrome E100 (E-6 slide), Tri-X 400, Ilford HP5 Plus 400, Fujifilm Superia X-TRA 400, Fujifilm Acros 100 II.
- **8 Scanner / Paper Profiles:** Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier (RA-4), Ilford Multigrade FB, ArrisCan / Cineon Log, plus LUT-backed paper profiles: Kodak Endura Premier (LUT), Kodak Portra Endura (LUT), Kodak 2383 Print (LUT).
- **9 Sampled H&D Profiles (`SLFP`):** `portra400`, `gold200`, `cinestill800t`, `vision500t`, `ektachromee100`, `superia400`, `trix400`, `hp5plus400`, `acros100` (Portra 160 uses the analytic fallback).
- **11 Output 3D LUTs (`33³`, tetrahedral):** 7 MIT `_sl` (`B18`, `C13`, `D12`, `D17`, `P06`, `P09`, `S11`) + 4 CC BY-SA `_sk` (`C13`, `D12`, `P06`, `P09`).
- **12 × 7-EV Latent Spectral + Grain Profiles (`-4..+2 EV`):** `portrait400`, `portrait160`, `portrait800`, `golden200`, `cinema800t`, `cinema400d`, `ectochrome100`, `ekstar100`, `kodachrome64`, `pro400h`, `ultra400`, `velvet50`.

</details>

---

## Project Structure

```text
SilverLab/
├── app/                                  # Android app (Kotlin 2.0 + Jetpack Compose)
│   ├── src/main/java/com/silverlab/film/
│   │   ├── MainActivity.kt               # Capture → Darkroom orchestration, permissions, export
│   │   ├── camera/RawCameraController.kt # Camera2 RAW_SENSOR, Burst 6×, Film-ISO metering, fixed AWB
│   │   ├── raw/                          # ColorScience, DngDecoder/Writer, LosslessJpegDecoder, RawFrame
│   │   ├── engine/                       # Sensitometry, FilmShaders, FilmGpuEngine, VulkanComputeBridge,
│   │   │                                 # FilmStock, ScannerProfile, LabRecipe, LutCube, Lut3DLoader,
│   │   │                                 # SampledCurve, LatentProfileLoader, FilmProfileCodec, DeviceTier
│   │   ├── ui/                           # CameraScreen, DarkroomScreen, GlViewfinderView, RollArchiveScreen,
│   │   │                                 # SplashOverlay, FilmVisualStyle, AppStrings (RU/EN)
│   │   ├── storage/                      # FilmRollManager, GalleryExporter (EXIF, Ultra HDR, watermark)
│   │   └── debug/DebugLogExporter.kt
│   ├── src/main/cpp/                     # Vulkan 1.1 compute engine (vulkan_engine.cpp, vulkan_jni.cpp)
│   │   └── shaders/                      # fft_radix2 · halation_psf_mul · ultra_emulsion · ultra_grain_dir
│   ├── src/main/assets/
│   │   ├── filmprofiles/                 # 9 sampled H&D profiles (.slfp) + manifest
│   │   ├── paperluts/                    # 3 calibrated C1+C2 paper pairs (.sllut) + manifest
│   │   ├── outputluts/                   # 11 post-sRGB 33³ LUTs (.sl3d) + manifest
│   │   ├── latentprofiles/               # 12 × 7-EV spectral/grain tables (.bin/.json) + manifest
│   │   └── credits/                      # Third-party licenses, attribution and changelog
│   └── src/test/                         # 12 JVM test classes (108 tests) + golden Fotufilm CSVs
├── ios/                                  # iOS 17+ port (SwiftUI + Metal)
│   ├── SilverLab.xcodeproj               # References ../app/src/main/assets as a folder reference
│   └── SilverLab/{Camera,Engine,Models,UI}
├── tools/                                # Python converters + golden comparison scripts
├── docs/                                 # Screenshots, sample photos, scanner calibration notes
├── README.md / README_RU.md
└── LICENSE                               # MIT (code)
```

> `_devlog/` (local engineering log, bug tracker, QA media) is git-ignored and not part of the repository.

---

## Tools & Data Pipeline

| Script | Purpose |
|---|---|
| `tools/fotufilm_to_silverlab.py` | Fotufilm JSON stock profiles → `.slfp` sampled H&D profiles |
| `tools/fotufilm_golden.swift` | Extracts golden curves from Fotufilm Core (`fotufilm_curves.csv`, `fotufilm_white.csv`) |
| `tools/sflut_probe.py` | Pocket Spektra `.sflut` (SFL2) → calibrated `C1+C2` paper pairs (`SLL1`) |
| `tools/opensourceluts_import.py` | OpenSourceLuts `_sl` (MIT) / `_sk` (CC BY-SA) → `SL_LUT3D` output LUTs |
| `tools/cube_to_silverlab_lut.py` | Adobe `.cube` (33³ / 65³) → `SL_LUT3D` |
| `tools/latent_tables_import.py` | `latent-spectral-tables` → 7-EV latent spectral/grain tables (`SLLT0001`) |
| `tools/golden_compare_v35.py` | Golden comparison: L* white point, RMS RGB, CIE ΔE on grey ramp + 12 patches |

Methodology notes on Status M density, density crosstalk matrices and paper curves live in [`docs/scanner_calibration_notes.md`](docs/scanner_calibration_notes.md). None of the bundled profiles claim universal calibration to a specific laboratory scanner.

---

## Device Compatibility

SilverLab runs on **Android 10+ (`minSdk 29`, `targetSdk 35`)** and adapts working resolution, ray count, and burst depth automatically via `DeviceTier`:

| Tier | Detection Criteria | Preview | Export | HQ Rays | Burst RAW |
|---|---|---:|---:|---:|---:|
| **`HIGH`** | > 7.2 GB RAM, > 4 cores | `1280 px` | `4096 px` | `64 (VK) / 16 (GL)` | `6×` |
| **`MID`** | 4.6–7.2 GB RAM | `1024 px` | `3072 px` | `32 (VK) / 10 (GL)` | `4×` |
| **`LOW`** | ≤ 4.6 GB RAM, ≤ 4 cores or low-RAM flag | `768 px` | `2048 px` | `24 (VK) / 6 (GL)` | `3×` |

- **50–200 MP sensors:** selects native `12–16 MP` binned `RAW_SENSOR` streams to prevent OOM during burst stacking.
- **Constrained Camera2 HALs & GPUs:** `ImageReader` falls back `8 → 4 → 2` buffers; unsupported burst requests fall back cleanly to `1× RAW`; GPUs without `RGBA16F` render targets fall back to `RGBA8`.
- **Thermal throttling:** Vulkan ray count steps down `64 → 32 → 24` with `PowerManager` thermal status.
- **Devices without `RAW_SENSOR`:** installable and usable as an offline DNG darkroom via **Import DNG**.

> [!TIP]
> Open `⚙` → **Diagnostics** to check Vulkan / GLES GPU status, run the built-in **Self-Test** (verifies all bundled assets: `9/9` film profiles, `3/3` paper LUT pairs, `11/11` output LUTs, `12/12` latent tables), or tap **Export Logs** to save a full diagnostic report (`Downloads/SilverLab/`) for GitHub issues.

---

## iOS Port (Swift + Metal)

A native iOS 17+ target lives in [`ios/SilverLab.xcodeproj`](ios/SilverLab.xcodeproj) (`0.40.1`, build `44`), built with SwiftUI, AVFoundation and Metal compute:

- `ios/SilverLab/Camera/RawCameraManager.swift` — 12-bit Bayer RAW and Apple ProRAW capture via AVFoundation.
- `ios/SilverLab/Engine/MetalFilmEngine.swift` + `FilmEmulsion.metal` — Metal compute kernels: 10-band spectral exposure, C-41 coupler unmix, halation, push/pull, 3D Boolean Poisson grain, 6-tetrahedron `33³` output LUT and 7-EV latent tables.
- `ios/SilverLab/Engine/AssetLoaders.swift` — reads the same `assets/` folder reference (`../app/src/main/assets`) as Android; no asset duplication.
- `ios/SilverLab/UI/` — `CameraView`, `DarkroomView` (grain zoom `4×`, recipes / film / scanner / LUT / sliders), `SplashView`.

**Scope note:** the iOS port is a lighter companion — single RAW capture, no Burst, no Vulkan FFT halation, no calibrated `C1+C2` paper LUTs and no Ultra HDR export; it shares the same 3D LUTs, latent tables, stocks and UI look.

- **Build in Xcode:** open `ios/SilverLab.xcodeproj`, select your Apple ID under *Signing & Capabilities*, and run on an iPhone.
- **Sideloading:** an unsigned `SilverLab-v0.40.1-ios.ipa` (for AltStore / SideStore / Sideloadly) is attached to the [v0.40.1 Release](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## Building from Source

**Android requirements:** JDK 17, Android SDK (API 35), Android NDK `27.2.12479018`, CMake `3.22.1`, Gradle 8.9 (wrapper), AGP 8.7.3, Kotlin 2.0.21. Set `ANDROID_HOME` or create `local.properties` with `sdk.dir=...`.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Release builds are unsigned (`app-release-unsigned.apk`); align with `zipalign -f -p 4` and sign with `apksigner`.

**iOS:** open `ios/SilverLab.xcodeproj` in Xcode 16+, set your signing team and run — or archive an unsigned `.ipa` for sideloading.

**JVM test suite — 12 classes, 108 tests:**

| Test class | Tests | Focus |
|---|---:|---|
| `SampledProfileTest` | 21 | `.slfp` / `.sllut` / `.sl3d` assets, C1 Hermite curves, attribution & version strings |
| `SensitometryTest` | 19 | H&D curve, push/pull constants, E-6 shadow floor, density → print, spectral mix |
| `ColorScienceTest` | 17 | Camera matrices, dual-illuminant interpolation, Bradford adaptation, CCT |
| `DngDecoderTest` | 14 | DNG parsing, packed bits, Predictor=2, ForwardMatrix1, round-trips |
| `OpenSourcesLutTest` | 11 | LUT1/SL_LUT3D decoding, B-fastest `SLL1` indexing, tetrahedral interpolation, burst/DNG checks |
| `FilmStockTest` | 7 | Stock metadata, balance CCT, scanner WB, film formats, recipe validity |
| `LosslessJpegDecoderTest` | 5 | Lossless JPEG SOF3 tiled/stripped decoding |
| `ExposureMatcherTest` | 3 | Linear RAW median luma helpers |
| `FilmIsoPriorityMeterTest` | 3 | Film-ISO metering monotonicity across ISO 100 / 400 / 800 |
| `GalleryExporterTest` | 3 | EXIF telemetry, LensShadingMap normalization, Ultra HDR Gainmap splicing |
| `CfaPatternTest` | 3 | Bayer CFA pattern helpers |
| `BurstRawMergerTest` | 2 | Pyramid alignment & Tukey burst merging |

Golden fixtures: `app/src/test/resources/golden/fotufilm_curves.csv`, `fotufilm_white.csv`.

---

## Licenses & Attribution

SilverLab's Kotlin, C++, GLSL, Swift and Metal source code is licensed under the **[MIT License](LICENSE)**.
Bundled third-party film profile and LUT datasets are strictly separated by license; full legal texts and modification logs are stored in `app/src/main/assets/credits/`.

<details>
<summary><b>Third-Party Data Attribution Table</b></summary>

| Asset Path | Upstream Source | License |
|---|---|---|
| `assets/outputluts/olut_*_sl.sl3d` | Jan Lohse ([`spectral_film_lut`](https://github.com/JanLohse/spectral_film_lut) via `Norton0924/OpenSourceLuts`) | **MIT** |
| `assets/filmprofiles/*.slfp` | Fotufilm (`© MUAStudio Inc.`, revision `b0fd4cf`) | **CC BY-SA 4.0** |
| `assets/paperluts/*.sllut` | [`spektrafilm`](https://github.com/andreavolpato/spektrafilm) by Andrea Volpato (via Pocket Spektra `.sflut`) | **CC BY-SA 4.0** |
| `assets/outputluts/olut_*_sk.sl3d` & `assets/latentprofiles/*` | `spektrafilm` via `OpenSourceLuts` / [`latent-spectral-tables`](https://github.com/relaxer12/latent-spectral-tables) | **CC BY-SA 4.0** |

- Attribution notices, full licence texts and the modification log: `app/src/main/assets/credits/` (`FOTUFILM_*`, `SPEKTRAFILM_*`, `SPECTRAL_FILM_LUT_*`, `LATENT_TABLES_*`, `CC-BY-SA-4.0.txt`, `CHANGELOG.md`).
- **No GPL code** (including `spektrafilm` sources), no Fotufilm Swift/Halide code, and no scanner ICC profiles are included — only profile/LUT data and original SilverLab code.
- Rendered photos exported by SilverLab are not covered by the profile licences.
- None of the bundled profiles represent a universal calibration to a real laboratory scanner.

</details>
