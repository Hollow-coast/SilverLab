<div align="center">

<img src="docs/assets/logo.svg" width="112" height="112" alt="SilverLab Logo" />

# SilverLab

**Analog Film Camera & Pocket Darkroom for Android & iOS**

[![Release](https://img.shields.io/badge/release-v0.39.0--beta-E88D4F?style=for-the-badge)](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.39.0)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#device-compatibility)
[![iOS](https://img.shields.io/badge/iOS-17%2B%20(Swift%20%2B%20Metal)-000000?style=for-the-badge&logo=apple&logoColor=white)](#ios-port-swift--metal)
[![GPU](https://img.shields.io/badge/GPU-Vulkan%201.1%20%2F%20GLES%203.0%20%2F%20Metal-5586A4?style=for-the-badge&logo=vulkan&logoColor=white)](#processing-pipeline)
[![Tests](https://img.shields.io/badge/unit%20tests-90%20passing-26F7C7?style=for-the-badge)](#building-from-source)
[![License](https://img.shields.io/badge/code-MIT-blue?style=for-the-badge)](LICENSE)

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

Standard smartphone cameras apply heavy automatic denoising, sharpening, and HDR before saving a photo, and most film apps simply put a color filter and noise overlay on top of that finished JPEG. **SilverLab** bypasses the phone's built-in image processing, reads the raw light data directly from the camera sensor, and develops it on the GPU using a physical model of analog film.

**How the algorithm works:**
1. **Raw light capture:** Takes a single raw sensor frame — or captures up to 6 rapid RAW frames and aligns them in small tiles to reduce night noise naturally, without digital smoothing.
2. **Negative development:** Maps linear light through real film response curves so bright areas roll off smoothly instead of clipping, simulates light scattering inside the film layers (including red halation around bright lamps), and generates 3D silver-halide grain directly inside the negative's density.
3. **Lab scanning & printing:** Inverts the virtual negative through a chosen scanner or photographic paper profile (such as Fuji Frontier, Noritsu, or Kodak Endura) and saves the result as a standard JPEG or Ultra HDR photo.

You can shoot through a live film viewfinder, organize shots into 36-frame virtual rolls, customize film stocks (*Kodak Portra, CineStill 800T, Ektachrome E100, Tri-X 400, Superia* and more), push/pull development, and ready-made recipes in the darkroom — or import DNG files from any other camera to develop offline.

> [!NOTE]
> SilverLab is open-source and currently in active development (**v0.39 beta**). Ready-to-install builds for Android (`.apk`) and iOS (`.ipa`) are available on the [Releases](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.39.0) page.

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
    C["3. Emulsion Physics<br/>10-Band Spectral · Halation · H&D · 3D Grain"]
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
- **Controls:** hardware **Volume Up / Down** shutter, tap-to-focus/meter, live RGB histogram, focus peaking, manual ISO/shutter, and bilingual **Russian / English (`RU / EN`)** interface.

### Emulsion, Optics & Output
- **Vulkan 1.1 Compute "Ultra Lab" (Android):** optional native C++/SPIR-V compute backend (`libsilverlab_vk.so`) with **2D Radix-2 FFT physical substrate halation** (pre-H&D Lorentzian PSF), **tiled 32–64 ray R2 Quasi-Monte-Carlo 3D silver-halide emulsion**, workgroup-shared DIR Eberhard micro-contrast, thermal-adaptive ray count, and native **FP16** (`VK_KHR_shader_float16_int8`) with automatic fallback to OpenGL ES 3.0.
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
| **`HIGH`** | ≥ 8 GB RAM, ≥ 8 cores | `1280 px` | `4096 px` | `16` | `6×` |
| **`MID`** | 5–7 GB RAM | `1024 px` | `3072 px` | `10` | `4×` |
| **`LOW`** | ≤ 4.5 GB RAM or low-RAM flag | `768 px` | `2048 px` | `6` | `3×` |

- **50–200 MP Sensors:** selects native `12–16 MP` binned `RAW_SENSOR` streams to prevent OOM during burst stacking.
- **Constrained Camera2 HALs & GPUs:** `ImageReader` falls back `8 → 4 → 2` buffers; unsupported burst requests fall back cleanly to `1× RAW`; GPUs without `RGBA16F` render targets fall back to `RGBA8`.
- **Devices without `RAW_SENSOR`:** installable and usable as an offline DNG darkroom via **Import DNG**.

> [!TIP]
> Tap the **`(i)`** button on the camera screen to run the built-in **Self-Test** (checks all bundled profiles and LUTs) or tap **Export Logs** to save a full diagnostic report (`Downloads/SilverLab/`) for GitHub issues.

---

## 🍎 iOS Port (Swift + Metal)

A native iOS target lives in [`ios/SilverLab.xcodeproj`](ios/SilverLab.xcodeproj) (iOS 17+, SwiftUI, AVFoundation 12-bit Bayer RAW & Apple ProRAW, Apple Metal compute shaders in `FilmEmulsion.metal`) sharing the exact same LUT and film profile assets from `app/src/main/assets/` without duplication.

- **Build in Xcode:** open `ios/SilverLab.xcodeproj`, select your Apple ID under *Signing & Capabilities*, and run on an iPhone.
- **Sideloading:** an unsigned `SilverLab-v0.38-ios-unsigned.ipa` (for AltStore / SideStore / Sideloadly) is attached to the [v0.38.0 release](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.38.0).

---

## 🧪 Building from Source

**Requirements:** JDK 17, Android SDK (API 35), Gradle 8.9.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

The JVM test suite (**90 unit & regression tests**) covers CFA Bayer demosaicing, Lossless JPEG SOF3 decoding, `DngWriter → DngDecoder` round-trips, tile-aligned Burst RAW merging, C1 Hermite curve matching against Fotufilm golden CSVs, 6-tetrahedron 3D LUT interpolation, 7-EV latent tables, and attribution integrity.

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
