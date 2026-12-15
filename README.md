# SilverLab — Physical Analog Film Camera & Darkroom for Android

> **Not a filter on top of a smartphone JPEG.** SilverLab is a full physical silver-halide emulsion simulator and Camera2 RAW darkroom for Android — built from the ground up to bring true 35mm analog film physics, laboratory sensitometry, and real-time GPU development to your pocket.

---

## Why SilverLab Stands Apart from Other Film Apps

Most mobile "film" apps apply a flat 1D tone curve and paste a static PNG grain overlay onto an already over-sharpened, ISP-denoised 8-bit JPEG. **SilverLab throws away the smartphone ISP pipeline entirely:**

| Feature | Typical Mobile Film Apps | **SilverLab (v0.38)** |
|---|---|---|
| **Image Input** | Processed 8-bit JPEG (baked-in HDR, sharpening, plastic denoising) | Pure **10/12/14/16-bit Bayer `RAW_SENSOR`** + hardware `LensShadingMap` |
| **Low-Light Strategy** | Aggressive AI smoothing ("watercolor" shadows) | **Multi-Frame Burst 6× RAW ("Night Halide")**: 64×64 tile-aligned Huber/Cauchy Bayer stacking (+1.8–2.5 EV clean shadow DR) + **16-bit Adobe DNG 1.4 archive** |
| **Color Science** | Arbitrary RGB sliders | **10-band Spectral Reconstruction (410–680 nm)** + **Sampled H&D Curves** (Fotufilm) + **Tetrahedral 33³ 3D LUTs** (Jan Lohse MIT & `spektrafilm` CC BY-SA) + **12 × 7-EV Spectral Tables** |
| **Film Grain** | Static noise overlay pasted on top | **3D Boolean Poisson Silver-Halide Crystal Simulation** (Newson et al., IPOL 2017) in the optical density domain + optional **`9³×7×9` Latent Dye-Grain Tables** |
| **Push / Pull Process** | Fake digital exposure slider (+EV) | **True Developer Tank Physics**: alters `γ`, `Dmin` fog, `Dmax`, and crystal clumping — never adds fake exposure |
| **Optical Character** | Digital smartphone edge-to-edge sharpness | **Depth-dependent Emulsion Turbidity**, **DIR-coupler acutance**, **630 nm Anti-Halation bounce**, and optional **Vintage 35mm Lens (`cos⁴` vignette + lateral CA + corner softness)** |
| **Display Output** | Standard SDR JPEG | **Android 14+ Ultra HDR (ISO 21496-1 Gain Map)** — specular highlights, neon signs, and CineStill 800T halation genuinely glow on OLED displays |
| **Privacy & Cost** | Subscriptions, cloud uploads, telemetry | **100% offline, open-source, zero trackers, zero subscriptions** |

---

## Key Capabilities

### 1. Pure Camera2 RAW & Multi-Frame Burst 6× ("Night Halide")
- Disables hardware noise reduction (`NOISE_REDUCTION_MODE_OFF`) and edge sharpening (`EDGE_MODE_OFF`) to capture untouched sensor photon counts.
- Applies hardware `STATISTICS_LENS_SHADING_CORRECTION_MAP` on GPU during Malvar-He-Cutler 5×5 demosaicing to eliminate RAW optical vignetting and edge color casts.
- **Burst 6× RAW:** captures up to 6 rapid Bayer frames, aligns each 64×64 tile in even-pixel CFA-preserving steps, merges with shot-noise-aware Huber/Cauchy outlier rejection (no handheld ghosting), and saves a real **16-bit uncompressed Adobe DNG 1.4** into your `35MM ROLLS` archive.
- Supports **Volume Up / Down** hardware shutter, tap-to-focus/meter, live RGB histogram, focus peaking, manual ISO/shutter, and external DNG import (including Lossless JPEG SOF3 DNGs).

### 2. Full Analog Darkroom on OpenGL ES 3.0
- **10 Film Stocks & 8 Scanner/Paper Profiles:** Kodak Portra 400 / 160, Gold 200, Vision3 500T, CineStill 800T, Ektachrome E100 (E-6 slide), Tri-X 400, Ilford HP5 Plus 400, Fujifilm Superia 400, Acros 100 II — paired with Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier RA-4, Ilford Multigrade FB, Cineon Log DI, and sampled paper LUTs.
- **11 Post-sRGB Tetrahedral 3D Output LUTs + All 12 × 7-EV Latent Spectral Profiles:** exact 6-tetrahedron GPU `sampler3D` interpolation covering `-4..+2 EV` exposure tables (`portrait400`, `portrait160`, `portrait800`, `golden200`, `cinema800t`, `cinema400d`, `ectochrome100`, `ekstar100`, `kodachrome64`, `pro400h`, `ultra400`, `velvet50`).
- **Grain Microscope (`1× → 4× → 8×`):** aspect-accurate real-time inspection of individual silver-halide crystals at up to 24 Monte-Carlo rays/pixel.
- **Light-Table Negative Mode:** inspect the physical developed C-41 orange-mask negative or E-6 positive slide.
- **Ultra HDR (OLED Gain Map):** shadows and midtones remain strictly authentic SDR (`1.0×`), while highlights and red halation bloom naturally into HDR headroom on Android 14+ OLED screens.

### 3. Cross-Device Adaptive Performance (`DeviceTier`)
SilverLab automatically detects RAM, CPU cores, Camera2 HAL depth, and GPU float-target support at startup so it stays fast and OOM-free across flagships, mid-range, and budget phones (`Android 10–15`, `minSdk 29`):
- **`HIGH` (≥ 8 GB RAM):** 1280px live preview, 4096px export, 16-ray HQ grain, 6× Burst RAW.
- **`MID` (5–7 GB RAM):** 1024px preview, 3072px export, 10-ray HQ grain, 4× Burst RAW.
- **`LOW` (≤ 4 GB RAM):** 768px preview, 2048px export, 6-ray HQ grain, 3× Burst RAW, automatic `RGBA16F → RGBA8` GPU fallback.
- **50–200 MP Sensors:** automatically selects native 12–16 MP binned `RAW_SENSOR` streams to prevent OOM during multi-frame stacking.
- **Built-in Diagnostics & Bug Reporter:** tap `(i)` → **Self-Test** (verifies all 9+3+11+12 bundled assets in ~70 ms) & **Export Logs** (saves full hardware/GPU/logcat report to `Downloads/SilverLab/` with one-tap share).
- **Bilingual UI:** Russian (`RU`) & English (`EN`) with instant toggle + 3-step interactive onboarding guide.

---

## Installation & Quick Start

1. Download `SilverLab-v0.38-release.apk` from the **Releases** page and install it on any Android 10+ (API 29+) device.
2. Grant Camera permission (or use **Import DNG** on devices without Camera2 RAW).
3. **Daylight:** shoot in `1× RAW`. **Indoors / Night:** toggle `BURST 6×` (`СЕРИЯ 6×`) for clean, noise-free shadows.
4. Use **Volume Up / Down** as a hardware shutter button.
5. In the **Darkroom**, start with **★ Recipes**, then explore **Film / Scanner / Output 3D LUT / Vintage 35mm Lens / Ultra HDR**.

---

## Building from Source

**Requirements:** JDK 17, Android SDK (API 35), Gradle 8.9.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

The test suite (**90 unit & regression tests**) verifies Bayer CFA demosaicing, Lossless JPEG DNG decoding, `DngWriter` 16-bit DNG round-trips, tile-aligned Burst RAW merging, C1 Hermite sensitometry against Fotufilm golden curves, 6-tetrahedron 3D LUT interpolation, 7-EV latent tables, and license attribution integrity.

---

## Licenses & Third-Party Attribution

SilverLab's Kotlin & GLSL source code is licensed under the **MIT License** ([LICENSE](LICENSE)).
Bundled third-party film profile and LUT datasets are strictly separated by license with full legal texts in `app/src/main/assets/credits/`:

| Asset Directory | Source | License |
|---|---|---|
| `assets/outputluts/olut_*_sl.sl3d` | Jan Lohse (`spectral_film_lut` via `Norton0924/OpenSourceLuts`) | **MIT** |
| `assets/filmprofiles/*.slfp` | Fotufilm (`© MUAStudio Inc.`) | **CC BY-SA 4.0** |
| `assets/paperluts/*.sllut` | `spektrafilm` by Andrea Volpato | **CC BY-SA 4.0** |
| `assets/outputluts/olut_*_sk.sl3d` & `assets/latentprofiles/*.bin` | `spektrafilm` via `OpenSourceLuts` / `relaxer12/latent-spectral-tables` | **CC BY-SA 4.0** |

No GPL, Swift, Halide, or `spektrafilm` source code is included. None of the bundled profiles claim to be a universal calibration to a real laboratory scanner.
