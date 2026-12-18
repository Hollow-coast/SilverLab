# Android v0.42 scientific QA A1: grain field

This measures **the Android grain model**, not film, a scanner, an individual
stock sample or a physical OnePlus sensor. It touches no real photographs,
records or camera. No model or coefficient was changed in A1. Only a
camera-free isolated **Debug** APK built as `com.silverlab.film.test042` is
supported. The only A1 backend measured here is the production Vulkan
grain-field dispatch, on the Android emulator (SwiftShader). A1 neither runs
GLES nor establishes real handset parity or performance.

## What is actually measured

Actual shipped `FilmStocks.DARKROOM_FAVORITES` and `FilmProfileRepository` load
the six applicable stock profiles. `GrainField.build` and the unmodified
`VulkanComputeBridge.runUltraGrainDirField` generate and run a two-pass
simulation's grain field at its native half-float transport and existing
1/4096 residual quantizer. Inputs are synthetic: the loaded CORE H&D curve
at prescribed relative log exposure, or fixed absolute/above-base density;
grains receive the corresponding 1/2048 quantized normalized density. No
client RAW/H&D development, subsequent GPU dye transform, processing
negatives, GPU screenshot, or display/JPEG readback enters the metric. In the
HP5+2 control the push belongs to the field settings and selects the scan
proxy; the base is still the virtual sampled CORE exposure ramp, not an
independently developed +2 roll. B&W optical reference development and
conventional grain are distinct from this test.

- 57 scene pairs (114 maps). Both pitches cover the same 384×384 µm tile
  inside a 36×24 mm model gate: 128² at 3 µm and 64² at 6 µm, 16 rays.
- Default **PHYSICAL**, all six: relative log₁₀(H) sloping ±0.08 around
  −2/0/+2 EV as inputs, separately report absolute D and net D above base.
  Scale tests compare across the same physical area, not equal image pixels.
- Opt-in **RMS_48**, Velvia and T-Max: 4 fixed model origins, legacy phase
  version 0 and two explicit synthetic phase digests (real ABI, seed
  IDs 17/29). Velvia holds both absolute D=1 and Dmin+1 separately;
  T-Max holds net D=1. These weights are not blue and red stock calibration.
- Extra controls: production **SCAN_16** Vision3 500T approximate scan proxy,
  **PHYSICAL** HP5 +2 routed to its pushed scan proxy, and true
  **PHYSICAL** zero grain in Vulkan. Those controls are not claims about
  the default profile or about a source photograph.
- Project code imports no captures. Both tests of `probe()` and each native
  `runUltraGrainDirField` must succeed; the latter has no GLES fallback.
  The manifest names all 114 cases and profile IDs, grid, density bounds,
  parameters and seeded identity. A1 rejects incomplete/mismatched pitch,
  duplicated cases, wrong phase/digest, missing dye data, or non-finite fields.

### Metric definitions and checks

Per layer, derive absolute (D_0) from KOTLIN sampled CORE bounds and its
native/reversal density sign. Apply the decoded Vulkan residual in native
normalized density, count out-of-range values before clamping, and compute
(D_1) and (T_i=10^{-D_i}). For each of 64 nonoverlapping physical aperture
centres on a tile, compute (-\log_{10}(\langle T_1\rangle/\langle T_0\rangle))
with a 48 µm diameter disk; the reported RMS unit is (1000\,\sigma) of those
64 paired density differences. Pixel disk weights use 12² oversampling, not
averaging D, using display sRGB, or selecting a single nearest pixel. The
64 cells have no independent-film-run confidence interval. A test of the
**whole** aperture→T→D pipeline uses constant transmission and a known
small modulation in linear T, checked against (2J_1(kR)/(kR)), with a
separate 32² disk integration check.

Report population cross-layer covariance and Pearson both per pixel and
after the disk. Mark constant-channel correlation as null (not 0).
When actual 81-band dye tables exist for the four colour profiles, also
replay those tables in independent FP64 into *unclamped linear sRGB*
transmission, using four-neighbour interpolation at common 12 µm sampled
centres. This is post-dye **model** covariance, not measured GPU output or
scanner channel coupling. Skip it for the two monochrome profiles.
Record density clipping and negative RGB separately. NPS uses a periodic
2D Hann, weighted-mean subtraction, two-sided FFT and window-power
normalization (D² mm²), a Parseval check, and 5 cy/mm common radial bins
below 80 cy/mm (both below the coarse Nyquist 83⅓ cy/mm). There is no
cross-grid comparison of out-of-band power or higher-frequency shape.

### What the six stock sources independently establish

Manufacturer numbers specify conditions, not SilverLab's accuracy.
No uncertainty/bar for the individual published granularity scalar/curve or
independent sample data was supplied in the cited references. No new PDFs,
scans, copyrighted curves or user files are redistributed with this QA.

| Profile | Primary independent material and actual conditions | What the Android QA does **not** establish |
|---|---|---|
| Portra 400 | [Kodak E-4050, pp. 3–4](https://kodakprofessional.com/sites/default/files/2025-07/e4050.pdf), C‑41; prints from 35mm PGI 37/59/89 at 4×6/8×10/16×20. | PGI is not diffuse RMS48. The PHYSICAL field, RGB covariance and NPS are modeled. An H&D/dye/MTF entry is not grain characterization. |
| Ektar 100 | [Kodak E-4046, pp. 3–4](https://kodakprofessional.com/sites/default/files/2025-07/e4046.pdf), C‑41; print PGI <25/38/66 under same format/sizes. | No independent RMS48, intrinsic RGB covariance or radial NPS anchor. |
| Vision3 500T | [Kodak H‑1‑5219t, p. 4](https://www.kodak.com/content/products-brochures/Film/VISION3-500T-Color-Negative-Film-7219-TECHNICAL-DATA.pdf), ECN‑2, three colour-layer density and granularity curves versus log relative exposure; 48 µm aperture. | Those curves are independent but not yet fitted/measured here in that laboratory domain. `NPSR` and opt-in SCAN16 only derive relative shape from two neighbouring 16mm scan frames with estimated 3.05 µm model pitch, not film-intrinsic cycles/mm, absolute amplitude or RGB covariance. |
| Velvia 50 | [Fujifilm AF3-0221E2, p. 7 §17](https://asset.fujifilm.com/www/py/files/2021-03/ea2c9af1559773b9801112deaa325d77/films_velvia-50_datasheet_01.pdf), E‑6 compatible, RMS 9, Ø48 µm, **Dmin+1**. | One scalar does not constrain NPS/RGB coupling or amplitude away from that D. The frozen A1 baseline's opt-in anchor internally targets absolute D=1; this is a coordinate/provenance mismatch, not a measured physical RMS error estimate. |
| HP5 Plus | [Ilford HP5 Plus technical sheet](https://www.ilfordphoto.com/amfile/file/download/file/1903/product/691/) ISO400/development guidance, no stock RMS48 in that sheet. [Fyhr, CC BY 4.0 dataset](https://doi.org/10.5281/zenodo.22170495) supplies a Nikon Coolscan V ED EI1600 +2 scan at nominal 4000dpi, 6.35µm. | `ACF1` is a scan-pipeline correlation proxy at that EI/development/scan, not unpushed 400 or camera-independent film grain. |
| T-Max 100 | [Kodak F‑4016, p. 8](https://www.kodakprofessional.com/sites/default/files/wysiwyg/pro/resources/f4016_TMax_100.pdf) RMS 8, Ø48 µm, net diffuse D=1, 12×, D‑76 /20 °C. | One scalar only; default PHYSICAL and reference D‑76 light table are not this opt-in field or a lab replica. |

`tools/foundation` is the existing authority for source registers and SLFP2
material; this does not add another calibration file. `RMS4` (manufacturer
scalar), `ACF1` (scanner evidence), and `NPSR` (scan-derived proxy) are not
interchangeable. [Newson et al.](https://doi.org/10.1111/cgf.13159) and
[Wiener](https://opg.optica.org/josa/abstract.cfm?uri=josa-52-6-669) are
models/methods, not measurements of these rolls. Legacy `Aperture.kt` uses
8-bit rendered green and an older reversal density target: it is not the
A1 acceptance metric.

## Reproduce

From the checkout, with a pinned descendant of the A1 reference commit, use
Python 3.9+, JDK17 and the Android SDK. `prepare` reads only allowlisted
tracked Android files from that commit, requires a new scratch directory
outside the checkout and does not run ADB or alter the checkout. The build
**fails** unless the opt-in isolated package is requested.

    tool=tools/p2/v042_grain_a1.py
    base=43aab71a03dbf62e498a64914336e155a259549f
    out=$(mktemp -d)
    python3 -B "$tool" selfcheck
    python3 -B "$tool" prepare "$base" "$out/android"
    (cd "$out/android" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true)

For the AVD-only reproduction, explicitly bind one disposable emulator
serial. Confirm `ro.kernel.qemu=1`, that aapt reports the exact Debug
application ID and that the APK requests no CAMERA. Use a fresh private
output directory for every capture. No device file is read except this QA
package's own generated output. Probe requires a new `files/A1` and refuses
a pre-existing directory; after saving and verifying the first artifact,
clear only this owned QA folder for a repeat. Do not clear the application
data, shared storage or logcat.

    pkg=com.silverlab.film.test042
    apk="$out/android/app/build/outputs/apk/debug/app-debug.apk"
    adb -s "$serial" shell getprop ro.kernel.qemu # require 1
    aapt dump badging "$apk"                     # verify isolated package; Debug build
    aapt dump permissions "$apk"                 # CAMERA must be absent
    adb -s "$serial" install -r -t "$apk"
    adb -s "$serial" shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez grain-a true
    pid=$(adb -s "$serial" shell pidof "$pkg" | tr -d '\r')
    adb -s "$serial" logcat -d --pid="$pid" -s GrainA:I AndroidRuntime:E > "$out/avd-field.log"

Wait for actual success **A1_DENSITY_FIELD_DONE** in this fresh PID's log
before transferring. A missing marker or A1 FAILED is failure. Record
time, shell package receipt, APK/base/field and analysis hashes separately.

    adb -s "$serial" exec-out run-as "$pkg" tar -C files/A1 -cf - . > "$out/avd-field.tar"
    python3 -B "$tool" extract "$out/avd-field.tar" "$out/field"
    python3 -B "$tool" analyze "$out/field" > "$out/metrics.json"

The first AVD evidence on base `43aab71a` (2026-12-18; PID 3911) yielded
114 actual fields. For example, the Green aperture mean, over the same
12 phase/ROI combinations, was Velvia opt-in absolute D=1→Dmin+1
**8.6668→8.9801** (3 µm) and **8.4527→8.7543** (6 µm) in 1000σD; the
independent aperture integrator agreed on the direction and ratio but not
on exact grid-discretization digits. T‑Max opt-in net D=1 was **7.6384**
and **7.4542** respectively on this simulation. No normalized density
clipping in these fields. The zero control stayed zero. These results
demonstrate the wrong Velvia anchor coordinate independently of its
absolute model mismatch; moving the anchor changes the amplitude schedule,
and does **not** establish improved absolute accuracy. An independent
physical workflow (repeat transparencies/negatives, calibrated instrument
or characterized scanner, source/process/aperture uncertainty) would be
needed for a claim comparing the film to the model.
