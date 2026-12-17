# Physical Foundation • Android preview

SLFP v2 assets live in app/src/main/assets/filmprofiles/v2. Data attribution and license for the embedded v1 profiles are in the parent manifest. Keep the local scientific archive under _devlog/science/v0.41 outside the APK. Record every new source, license, processing condition and failed retrieval in JOURNAL.md and link its location in _devlog/HANDOFF.md. INDEX.tsv contains relative paths, lengths, SHA-256 and origins. Review changes before running archive.py --record.

## Reproduction from repository root

Use JDK 17, Android SDK, Python 3, PyMuPDF and NumPy. The first two commands refresh inputs and require the local archive. Omit them to test the checked-in numerical tables. The packer only requires the standard library. Use pack.py without --check for an intentional rebuild.

    python3 tools/foundation/extract.py _devlog/science/v0.41/datasheets
    python3 tools/foundation/collect.py
    python3 tools/foundation/pack.py --check
    ./gradlew :app:testDebugUnitTest --rerun :app:assembleDebug :app:assembleRelease
    python3 tools/foundation/validate.py
    python3 tools/p2/scan_validation.py _devlog/science/v0.41/inputs/D65
    python3 tools/p2/external_check.py _devlog/science/v0.41/inputs/TriLED
    python3 tools/foundation/archive.py

See tools/p2/README.md for isolated device checks. baseline.json records the first six comparisons. A 0.0001 D increase above baseline MAE, RMSE or peak triggers review. This is a software regression check. It cannot certify realism.

## Binary layout

All numbers little endian. Header comprises ASCII SLFP, uint32 version 2, chunk count and total chunk bytes. Each chunk has a four-character tag, uint32 payload length and payload. Append SHA-256 over header and chunks. Maximum 1 MiB and 64 chunks. META holds a UTF-8 identifier. CORE holds one unchanged v1 file. PROV holds UTF-8 TSV rows (tag, evidence class, units, conditions, HTTPS source, source digest) for every data block. Optional numerical blocks start with uint32 rows and columns, then row-major float32. Unknown blocks with provenance may be skipped. Android loads v2, falls back to v1 then the analytic model.

SCAN supplies a D65 density transform for the existing calibration path. Other blocks are evidence only. HREF stores EV and density, MTFR spatial frequency and percent response, RMS4 diffuse granularity, ACF1 HP5 pushed scan statistics and NPSR normalized 16 mm scan power. Do not equate scanned power with an intrinsic emulsion spectrum.

## Interpretation

Inspect app/build/reports/foundation/density.csv and mtf.csv. Portra and Ektar use the chart grey reference, Vision uses camera stops. HP5, T-Max and Velvia are aligned at D=1, measuring shape only. Velvia uses green. Vision and Velvia include manual readings. MTF50 is reference-only and censored outside the sampled band. HP5 lacks MTF here. Shared manufacturer sources can make errors artificially small. The TriLED check changes illumination on the same negatives. A separate, controlled roll is still needed for independent validation.

## 81-band Android experiment

In Darkroom → Film select a reference stock and enable Spectrum. SENS, BASI, ILLU, DYES, CMFS and BASE are 81 rows with wavelengths 380 through 780 nm. The Mallett–Yuksel basis maps linear sRGB to one possible spectrum. For non-emissive RGB in [0,1] it models reflectance. HDR values are linear extensions. Integrating the D65-weighted basis against each layer once gives the exact 3×3 projection of this discrete linear model. Film balance still uses RGB gains. The mode cannot recover unique scene spectra or individual LED lines.

On the negative/slide light table only, apply 10^(-D) per wavelength and integrate with the CIE 1931 observer. Net channel densities are proxies for dye amounts. Signed increments are retained, total D is clamped at zero. Without a separate base table the model assumes zero extra base. Positive prints retain their existing paper/scanner path. IT8 inspection selects legacy exposure to protect the existing fit. Do not copy experiment fits into SCAN.

SensorNoise reads per-frame Camera2 S,O pairs in CFA order or DNG 51041 in plane order. This augments the existing camera matrix and white balance. It does not supply measured spectral response curves for a phone. After propagation through white balance and the camera matrix, the estimated neutral-patch variance scales the existing chroma filter. The normalization 0.015 and limits are heuristics. The single burst attenuation remains 1/sqrt(frame count), not a measurement of locally accepted frames. Missing metadata keeps the existing behavior.

Run the two tools/p2 scan checks above with SLFP_SPECTRAL81=1 to compare the experimental projection. For device checks add --ez spectrum true to both RAW probe launches in tools/p2/README.md. The test expects raw.pixls.us #4128 with NoiseProfile. Full RAW uses Portra 400. Six low-resolution light-table renders exercise the spectral branches.

## Spectral positive printing

Enable Spectrum and select Portra 400 + Kodak Endura Premier (LUT) or Vision3 500T + Kodak 2383 (LUT). In positive view the E407 or P238 receiver table replaces C1. At each wavelength the model integrates a 3200 K Planck source times 10^(-max(0,base+netD·CMY)) times receiver sensitivity. Divide each layer by its response at H=0.18, add log10 of the ratio times print contrast to the neutral C2 exposure. C2 still models the developed print. These are modeled printer lights and approximate dye amounts. Other pairings retain the existing transforms.

PCAL records the Portra-only regularized projection. BASI, SENS and the original projection are preserved. Fit on 945 D65 observations with zero-sum row updates and the green record locked. The primary comparison influenced model selection. Additional validation uses the held-out colours at other exposures on the same negatives. No paper-reflectance measurements are implied.

After compiling the Android JVM classes, regenerate runs/print/fit.json via a temporary file using:

    python3 tools/foundation/fit_portra.py _devlog/science/v0.41/inputs/D65
    python3 tools/foundation/portra_control.py _devlog/science/v0.41/inputs/D65

Review before updating the recorded fit. Rebuild collect.py, pack.py, and rerun tests as above. The probe with --ez spectrum true now uses Portra 400 with Endura Premier for full RAW and compares both spectral print pairs in preview.
