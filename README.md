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
  <a href="#device-compatibility">Compatibility</a> •
  <a href="#building-from-source">Build</a> •
  <a href="#licenses--attribution">Licenses</a>
</p>

</div>

---

Standard smartphone cameras run aggressive automatic denoising, sharpening, and tone mapping before saving an 8-bit JPEG, and typical film apps only apply a color overlay on top of that finished picture. **SilverLab** bypasses the phone's built-in ISP processing, reads linear 10–16-bit Bayer `RAW_SENSOR` data straight from the camera sensor, and develops it on the GPU (**Vulkan 1.1 Compute / OpenGL ES 3.0** on Android, **Apple Metal** on iOS) using a physical model of analog silver-halide film.

**How the pipeline works:**
1. **Linear RAW capture:** Captures a single `RAW_SENSOR` frame — or aligns and merges up to 6 rapid Bayer frames (`64×64` tiles) to cut night noise naturally without digital smoothing, archiving the result as a 16-bit Adobe DNG.
2. **Emulsion & optical physics:** Applies `LensShadingMap` correction, 10-band spectral reconstruction (`410–680 nm`), **2D Radix-2 FFT physical halation** (Lorentzian substrate reflection around bright light sources), datasheet H&D characteristic curves, and **3D Boolean Poisson silver-halide grain** directly inside the negative's optical density.
3. **Lab scanning & printing:** Inverts the virtual negative through a chosen scanner or photographic paper profile (*Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura RA-4, Ilford Multigrade FB*), optional `33³` tetrahedral 3D LUTs, and exports either a standard JPEG or an Android 14+ **Ultra HDR (`Gainmap`)** photo.

Shoot through a minimalist live film viewfinder with optical zoom pills and collapsible controls, collect shots in 36-frame virtual rolls, compare **Original RAW vs. Developed Film** at up to `16×` zoom in the darkroom, or import DNG files from any other camera to develop offline.

> [!NOTE]
> SilverLab is open-source and currently in active development (**v0.40.1 beta**). Ready-to-install builds for Android (`.apk`) and iOS (`.ipa`) are available on the [Releases](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1) page.

---

## 📱 Screenshots

<div align="center">
<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/01_viewfinder.jpg" width="210" alt="Live Film Viewfinder" /><br />
      <sub><b>Live GL Viewfinder</b><br />Histogram, Burst 6×, RU/EN</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/02_darkroom.jpg" width="210" alt="Darkroom" /><br />
      <sub><b>GPU Darkroom</b><br />Recipes, Film, Scanner, 3D LUTs</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/03_grain_microscope.jpg" width="210" alt="Grain Microscope 4x" /><br />
      <sub><b>Grain Microscope (4×)</b><br />3D Boolean Poisson crystals</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/04_diagnostics.jpg" width="210" alt="Diagnostics & Self-Test" /><br />
      <sub><b>Diagnostics & Self-Test</b><br />DeviceTier, RAW lenses, Log export</sub>
    </td>
  </tr>
</table>
</div>

---

## 📸 Sample Photos

Unedited exports developed directly on-device (OnePlus 13, Camera2 `RAW_SENSOR`):

<div align="center">
<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/samples/cinestill_800t_courier_snow.jpg" width="380" alt="CineStill 800T — Night Snow & Headlight Halation" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Burst 6× RAW · Ultra HDR · Highlight halation on snow</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/samples/cinestill_800t_lamp_halation.jpg" width="380" alt="CineStill 800T — Bright Lamp Red Halation" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Direct bright LED source · Physical red halation</sub>
    </td>
  </tr>
</table>
</div>

---

## 🔬 Processing Pipeline

```mermaid
flowchart TD
    A["1. Capture<br/>RAW_SENSOR (1× / Burst 6×) → 16-bit DNG"]
    B["2. Linear RAW (RGBA16F)<br/>5×5 Demosaic · LensShadingMap · 1/√N Denoise"]
    C["3. Emulsion Physics (Vulkan FP16 / GLES)<br/>10-Band Spectral · 2D FFT PSF Halation · H&D · 64-Ray 3D AgX + DIR"]
    D["4. Print & Color<br/>Paper / Scanner (C1+C2) → 33³ Tetrahedral LUT"]
    E["5. Export<br/>JPEG + EXIF · Android 14+ Ultra HDR Gainmap"]

    A --> B --> C --> D --> E
```

---

## 🎞️ Features

### Capture & RAW Processing
- **Pure Camera2 `RAW_SENSOR`:** disables `NOISE_REDUCTION_MODE` and `EDGE_MODE`, applies `STATISTICS_LENS_SHADING_CORRECTION_MAP` during demosaicing, and uses `SENSOR_FORWARD_MATRIX1` for calibrated linear sRGB conversion.
- **Multi-Frame Burst 6× RAW:** captures up to 6 rapid Bayer frames, aligns each `64×64` tile in even-pixel steps (preserving CFA phase), merges with shot-noise-aware Huber/Cauchy outlier rejection, and saves the merged negative as a standard **16-bit uncompressed Adobe DNG 1.4** (`DngWriter`).
- **DNG Import & 35mm Roll Archive:** opens external DNG files (including Lossless JPEG SOF3 tiled/stripped DNGs) and organizes captured negatives into 36-frame virtual rolls.
- **Minimalist Viewfinder & Controls:** unobstructed 3:4 liveview with zero-shift floating top Tools/Exposure overlay (`⚙️`) and bottom Film/Recipes tray (color-coded 35mm canisters, cinema reels & scanner cards), hardware-calibrated optical zoom switcher (`0.7× / 1× / 3.3×` from `SENSOR_INFO_PHYSICAL_SIZE`) with a compact focal-length bubble (`15mm / 22mm / 73mm`), hardware **Volume Up / Down** shutter, **Original RAW (`ORIG`)** comparison & pannable `4×–16×` Grain Microscope in Darkroom, and full **Russian / English (`RU / EN`)** localization.

### Emulsion, Optics & Output
- **Vulkan 1.1 Compute "Ultra Lab" (Android):** native C++/SPIR-V compute backend (`libsilverlab_vk.so`) running three studio-grade physics modules in HQ mode: (A) **Multi-scale 2D Radix-2 FFT physical substrate halation** (narrow Mie turbidity + medium base bounce + wide exponential-Lorentzian reflection tail added pre-H&D), (B) **tiled 32–64 ray Sobol + Blue-Noise R2 quasi-Monte-Carlo bi-modal 3D AgX crystals** with `workgroupShared` DIR Eberhard edge micro-contrast, and (C) **native FP16 (`VK_KHR_shader_float16_int8` / `RGBA16F`) with 32-bit float accumulators** (`log10(E)` & 64-ray sum) for zero shadow banding, plus automatic fallback to OpenGL ES 3.0.
- **Sensitometry & Color:** 10-band smooth spectral reconstruction (`410–680 nm`), 9 sampled Fotufilm H&D profiles (`SLFP`), 3 stock-matched C1+C2 paper LUT pairs (`SLL1`), 11 post-sRGB `33³` tetrahedral Output 3D LUTs (`7 MIT` + `4 CC BY-SA`), and all **12 × 7-EV (`-4..+2 EV`)** latent spectral & dye-grain tables (`SLLT0001`).
- **Grain Synthesis:** 3D Boolean Poisson silver-halide model (Newson et al., IPOL 2017) in the optical density domain with luminance-weighted chroma correlation, plus optional `9³×7×9` latent dye-grain tables.
- **Physical Push / Pull:** modifies developer tank contrast (`γ`), base fog (`Dmin`), `Dmax`, and crystal clumping without adding artificial digital exposure gain.
- **Vintage 35mm Lens Option:** optional `cos⁴(θ)` optical vignetting, field-curvature corner softness, and subtle lateral chromatic aberration.
- **Ultra HDR Export (Android 14+):** writes ISO 21496-1 `Gainmap` JPEGs keeping shadows/midtones strictly at `1.0×` SDR while letting specular highlights and halation extend into OLED HDR headroom.

<details>
<summary><b>Bundled Film Stocks, Scanners & LUTs</b></summary>

- **10 Film Stocks:** Kodak Portra 400, Portra 160, Gold 200, Vision3 500T (5219), CineStill 800T, Ektachrome E100 (E-6 slide), Tri-X 400, Ilford HP5 Plus 400, Fujifilm Superia X-TRA 400, Neopan Acros 100 II.
- **8 Scanner / Paper Profiles:** Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier RA-4, Ilford Multigrade FB, Cineon Flat Log, plus sampled paper LUTs (Kodak Endura Premier, Kodak Portra Endura, Kodak 2383).
- **11 Post-sRGB Output 3D LUTs (`33³`, tetrahedral):** 7 MIT (`_sl` from Jan Lohse's `spectral_film_lut`) + 4 CC BY-SA 4.0 (`_sk` from `spektrafilm`).
- **12 × 7-EV Latent Spectral + Grain Profiles (`-4..+2 EV`):** `portrait400`, `portrait160`, `portrait800`, `golden200`, `cinema800t`, `cinema400d`, `ectochrome100`, `ekstar100`, `kodachrome64`, `pro400h`, `ultra400`, `velvet50`.

</details>

---

## ⚙️ Device Compatibility

SilverLab runs on **Android 10–15 (`minSdk 29`, `targetSdk 35`)** and adapts working resolution, ray count, and burst depth automatically via `DeviceTier`:

| Tier | Detection Criteria | Preview | Export | HQ Rays | Burst RAW |
|---|---|---:|---:|---:|---:|
| **`HIGH`** | ≥ 8 GB RAM, ≥ 8 cores | `1280 px` | `4096 px` | `64 (VK) / 16 (GL)` | `6×` |
| **`MID`** | 5–7 GB RAM | `1024 px` | `3072 px` | `48 (VK) / 10 (GL)` | `4×` |
| **`LOW`** | ≤ 4.5 GB RAM or low-RAM flag | `768 px` | `2048 px` | `32 (VK) / 6 (GL)` | `3×` |

- **50–200 MP Sensors:** selects native `12–16 MP` binned `RAW_SENSOR` streams to prevent OOM during burst stacking.
- **Constrained Camera2 HALs & GPUs:** `ImageReader` falls back `8 → 4 → 2` buffers; unsupported burst requests fall back cleanly to `1× RAW`; GPUs without `RGBA16F` render targets fall back to `RGBA8`.
- **Devices without `RAW_SENSOR`:** installable and usable as an offline DNG darkroom via **Import DNG**.

> [!TIP]
> Open the **`⚙️` Tools** drawer on the camera screen and tap **Diagnostics** to check Vulkan / GLES GPU status, run the built-in **Self-Test** (checks all bundled profiles and LUTs), or tap **Export Logs** to save a full diagnostic report (`Downloads/SilverLab/`) for GitHub issues.

---

## 🍎 iOS Port (Swift + Metal)

A native iOS target lives in [`ios/SilverLab.xcodeproj`](ios/SilverLab.xcodeproj) (iOS 17+, SwiftUI, AVFoundation 12-bit Bayer RAW & Apple ProRAW, Apple Metal compute shaders in `FilmEmulsion.metal`) sharing the exact same LUT and film profile assets from `app/src/main/assets/` without duplication.

- **Build in Xcode:** open `ios/SilverLab.xcodeproj`, select your Apple ID under *Signing & Capabilities*, and run on an iPhone.
- **Sideloading:** an unsigned `SilverLab-v0.40.1-ios.ipa` (for AltStore / SideStore / Sideloadly) is attached to the [Releases](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1) page.

---

## 🧪 Building from Source

**Requirements:** JDK 17, Android SDK (API 35), Android NDK `27.2.12479018`, CMake `3.22.1`, Gradle 8.9.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

The JVM test suite (**108 unit & regression tests**) covers CFA Bayer demosaicing, Lossless JPEG SOF3 decoding, `DngWriter → DngDecoder` round-trips, tile-aligned Burst RAW merging, C1 Hermite curve matching against Fotufilm golden CSVs, 6-tetrahedron 3D LUT interpolation, 7-EV latent tables, and attribution integrity.

---

## 📄 Licenses & Attribution

SilverLab's Kotlin and GLSL source code is licensed under the **[MIT License](LICENSE)**.
Bundled third-party film profile and LUT datasets are strictly separated by license; full legal texts and modification logs are stored in `app/src/main/assets/credits/`.

<details>
<summary><b>Third-Party Data Attribution Table</b></summary>

| Asset Path | Upstream Source | License |
|---|---|---|
| `assets/outputluts/olut_*_sl.sl3d` | Jan Lohse ([`spectral_film_lut`](https://github.com/JanLohse/spectral_film_lut) via `Norton0924/OpenSourceLuts`) | **MIT** |
| `assets/filmprofiles/*.slfp` | Fotufilm (`© MUAStudio Inc.`) | **CC BY-SA 4.0** |
| `assets/paperluts/*.sllut` | [`spektrafilm`](https://github.com/andreavolpato/spektrafilm) by Andrea Volpato | **CC BY-SA 4.0** |
| `assets/outputluts/olut_*_sk.sl3d` & `assets/latentprofiles/*.bin` | `spektrafilm` via `OpenSourceLuts` / [`latent-spectral-tables`](https://github.com/relaxer12/latent-spectral-tables) | **CC BY-SA 4.0** |

No GPL, Swift, Halide, or `spektrafilm` source code is included. None of the bundled profiles represent a universal calibration to a real laboratory scanner.

</details>
