# Reproducing the reference grain and optical checks

This code is an **opt-in** scientific model, not a film calibration or a new release. The normal Darkroom defaults are unchanged. In Film, look for the stock's reference MTF; in Sliders/Grain, select the 48 µm model on T-Max 100 or Velvia 50 (zero push/pull). Enable the conservative optical mode separately. JPEG, scanner LUTs, the vintage lens and printing are nonlinear: do not measure the conservation of a *linear optical operator* after them.

## Reference data and units

- See [the source register](../foundation/sources.tsv), [reference tables](../foundation/reference.json), [SLFP2 metadata](../../app/src/main/assets/filmprofiles/v2/index.json) and [credits](../../app/src/main/assets/credits/). Manufacturer samples and source conditions already shipped; no new scan or image is bundled here. Android retains its existing detailed scientific records. iOS validates the digest, chunk bounds and provenance coverage for the six reference stocks and uses only supported RMS4/MTFR values. Missing/inapplicable data falls back, not zero.
- T-Max 100/D‑76: 0.008 optical density SD at net D=1 (above base+fog). Velvia 50: 0.009 D at **Dmin+1**, [Fujifilm AF3-0221E2 §17, p. 7](https://asset.fujifilm.com/www/ec/files/2021-03/504bb3a73b6844059395515b32c49aa4/films_velvia-50_datasheet_01.pdf#page=7), archive SHA-256 `668844e4cf81d5d234645c90d0b3217ed81c3be925a063b4752f7a71c3954d4c`. Both specify a 48 µm diameter aperture. These two scalars constrain the amplitude of the green/luminance density residual at **one density each**, not the shape of the NPS. The continuous model uses 32 waves with fixed frequencies and weights in two spatial frequency bands with an analytic box filter per image pixel. It normalizes against the transform of a 48 µm circular aperture, and scales SD with a bounded heuristic density envelope. This is not a measured crystal-size distribution, or a color covariance model. In the opt-in RMS48 mode, a verified original RAW container selects a stable [per-original phase realization](RMS48_REALIZATIONS.md); unverifiable inputs use the historical phases. The Velvia field is shared between channels. Keep the prior grain mode for its different texture. In arbitrary format/crop tests, never interpret pixel units as film micrometres.
- Android v0.42 uses the corrected Velvia reversal reference: normalized developed density is `1 − 1/(Dmax − Dmin)`. Earlier Android opt-in Velvia RMS48 recipes retain their phase, geometry, mode and recipe schema, but their modeled amplitude changes; no rescaling to force an absolute match was applied. Default PHYSICAL and T-Max 100 are unchanged. This corrects the density coordinate, not calibration accuracy. Shared Velvia SLFP2 `RMS4` condition text (`D=1` / p. 8) and the iOS implementation are not revised in this Android slice. Do not use the legacy 8-bit `tools/p2/Aperture.kt` reversal target as validation; see [native field QA](../p2/GRAIN_A1.md).
- Manufacturer MTFR points span **3–60 cycles/mm**; MTF50/MTF10 is the first *downward bracket* with interpolation in log-frequency. RGB channels are listed separately where supplied, otherwise the source's G or Y. No crossing in band is “—”, not zero or an extrapolation. These are **film** references, not lens transfer and not an inverse filter. Example: Portra R MTF50 ≈40.1, G and B are unbracketed.
- The conservative operator samples three normalized symmetric rings (12, 45, 130 µm, 8 directions each) on the linear source with mirror-edge extension and nonnegative channel weights. More red energy reaches the outer band. Radii, weights and tint are **model settings**, not an optical bench measurement. The GPU check distinguishes impulse sum, flat field and repeatability from real-film PSF/halation accuracy. Android runs this optics stage on GLES even when choosing Vulkan for grain; that is not a full Vulkan port.
- The Android recipe exchange writes v1 for old modes without new optics and v2 if selecting RMS48 and/or conservative optics. v1 still reads unchanged, v2 has an explicit boolean. Older apps cannot reproduce a v2 recipe; turn off both new options to exchange a v1 recipe.

## Run locally

From the checkout root:

```sh
python3 tools/strategy/grain48.py --check
python3 tools/strategy/optics.py --check
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
# macOS with Apple Metal GPU; compiles the *production* MSL and loads SLFP2 + SLM1:
bash tools/strategy/check_metal.sh
bash tools/strategy/check_rms48_phases.sh
xcodebuild -project ios/SilverLab.xcodeproj -scheme SilverLab -configuration Debug \
  -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
xcodebuild -project ios/SilverLab.xcodeproj -scheme SilverLab -configuration Debug \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
# Requires an *installed* iOS runtime; creates/disposes its own temporary iPhone.
bash tools/strategy/simulator_smoke.sh /tmp/silverlab-new-empty-directory
```

The JVM tests exercise metadata and missing data, physical branches, crop and pixel scale, MTF bracketing and both recipe versions. The host GPU check exercises six stocks at three exposure levels through the shipped emulsion shader; 512×512-sample density fields are independently integrated with a discrete disk. It compares 2 µm/4 µm sampling and crop alignment, checks neutral monochrome and finite output, and probes the optical impulse in a 192² image at 3 and 7 µm/pixel, including boundaries. This is **not** iPhone capture, Snapdragon parity, or a calibrated scan. Compare statistical properties to film; compare pixels only between implementations using the same input and field.

The simulator smoke launches the installed app with a Debug-only switch, imports a **synthetic** PNG through the same file decoder as Files, opens Darkroom and checks the native full-frame export. A 1728×256 original exceeds the preview limit. On Metal-capable simulators it compares the same export before/after a 4× loupe render and verifies grain-on/off exported RGB differs. Results and a simulator screenshot are retained in CI. A simulator with no Metal reports **IMPORTED_NO_METAL**; this certifies only launch/import, not image processing. Photos picker gestures, real Bayer/ProRAW capture, hardware memory/performance and writing to a real Photos account are separate physical-device tests. The full-frame export is bounded to 4096 px long edge and 12 MP area, with no upscaling or tiling. A 160 MiB file limit, 200 MP raster-header limit (ImageIO thumbnail decode) and 60 MP RAW limit are input guards, **not** claims of 200 MP rendering.


See also [the separate T-Max 100 / D-76 reference negative](D76.md) and its native GLES/Metal validation.

[HP5+ long-exposure reciprocity](HP5.md): primary source, shutter evidence and reproducible metadata tests.

[C05 paired native Bayer photon-transfer pilot](PTC.md): sample protocol, command-line fit and source diagnostics.

[C06 paired Callier measurement](CALLIER.md): collect the same HP5+ patches in two geometries; reproduce only with linear ROI data. No app preset.

[C07 spectral negative readout](SPECTRAL_SCAN.md): same developed optical densities, independently supplied light and sensor response, no rendering integration.

[C08 linear slanted-edge SFR](SLANTED_EDGE.md): protocol, 16-bit ROI CLI, square-pixel synthetic oracle and calibrated sampling units.

[C09 finite-band native CFA response](CFA_RESPONSE.md): four device-site measurements on a single checked optical reference scale; no generated camera profile.

[C10 scene metamer witness](METAMER_SCENE.md): identical linear camera responses, different modeled film-layer exposures under one specified light; no RGB inversion or stock calibration.

[C11 closed 1D reaction–diffusion](REACTION_DIFFUSION.md): dimensionless developer/product balance and reproducible adjacency controls; no calibrated kinetics or app filter.

[Android print-master export](HIBIT_EXPORT.md): verified float/half readback, no silent RGBA8 promotion, without changing the separate iOS Photos exporter.

[RMS48 frame geometry](RMS48_GEOMETRY.md): same original film-field coordinates across working sizes and both Android/iOS render paths.

[Conservative optical geometry](OPTICS_GEOMETRY.md): original oriented frame units, synthetic edge/impulse/ROI checks, and why resized rasters do not change the physical radius.

[iOS Endura C1+C2](ENDURA_PAPER.md): one explicit Portra 400 paper-model choice, source units, validation and fallback.

[Portable T-Max/D-76 negative](D76_NEGATIVE.md): bounded SLD1, exact density units and cross-platform local import/export.

[iOS Vision3 500T → Kodak 2383](VISION2383_PRINT.md): opt-in projection C1+C2, verified shared cube/H&D sources, and existing analytic fallback.

[iOS color PNG16 print master](COLOR_PRINT_MASTER.md): strict high-bit sRGB Files export from an eligible native-looking Bayer positive, separate from ordinary JPEG and linear Gray16.

[iOS Darkroom orientation](IOS_ORIENTATION.md): absolute EXIF and loupe geometry for RAW/bitmap, upright legacy JPEG, and independent high-bit/archive boundaries.

[Android RAW code levels](RAW_CODE_LEVELS.md): per-site clipping and p99.9 of eligible original Bayer codes, separate from the preview histogram and sensor-noise measurements.
