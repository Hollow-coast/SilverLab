# C05: measuring temporal noise before the ISP

This is an **engineering photon-transfer pilot**. Its output is not a phone calibration, EMVA conformance test, film grain profile, sensor QE, or proof that a vendor DNG is unprocessed. No number from this tool drives the app. In Darkroom, “reported” identifies metadata; it does not mean “measured here.”

## Capture a compatible series

1. Use one known single-exposure Bayer readout on the **same physical module**, sensor/readout mode, ISO and analog/digital gain. Disable burst, HDR, exposure fusion, in-camera noise reduction and automatic channel operations. Record enough external context to attest the capture method; TIFF text alone cannot prove it. An isolated image is not a usable dataset.
2. Fix focus, frame and temperature. For flats, use a uniform diffuse, flicker-free source; prefer a settled fixed shutter with controlled light steps. Take separate consecutive A/B frames, not copies or derived exports. Take dark A/B with the lens/light fully blocked at **every** shutter value used by the flat pairs. Avoid clipping, severe gradients and shadow black clipping. Keep original full-sensor RAW bytes.
3. Measure at least **6 training flat levels + 2 distinct holdout flat levels** plus at least one dark pair for each used shutter. With one shutter the absolute minimum is 9 pairs/18 unique originals. Prefer ~8 independent pairs per condition, 8 training and 4 holdout levels, and repeat the whole protocol separately for at least two fixed ISOs; no pooling between ISO/gain/modes. Lock the holdout before looking at the fit.
4. Choose one common even `[x,y,width,height]` ROI in native pixel coordinates, entirely within ActiveArea: even width/height, both ≥32 and at most 262,144 pixels. Reject poor/stabilizing light rather than tuning a patch until it agrees. Record start/end temperature, module and mode locally; use nonpersonal identifiers in the manifest.

Pilot decoder: classic TIFF DNG with one uncompressed, striped, unsigned **16-bit** RGB Bayer IFD, native samples kept in DN; 128 MiB file, 50 MP raw header and 300 pairs maximum. Not camera JPEG, ProRAW/LinearRaw, stack/HDR, compressed or tiled DNG, undoing the ISP, pixel-shift, unusual black tables/black deltas or transforming opcodes. Explicit valid `CFAPlaneColor` permutations are resolved offline. Odd `ActiveArea` origin is deliberately rejected rather than assigning incorrect CFA sites. Refuse invalid/conflicting metadata and duplicate raw pixel payloads. Decompressing an unsupported file elsewhere does not prove its codes still have the original character. The purpose is to test a bounded path, not to list all supported app RAW inputs.

## Reproduce

Python 3.9+ using only standard-library modules. From the checkout root:

```sh
python3 tools/strategy/ptc_fixture.py /tmp/sl-ptc-fixtures
python3 tools/strategy/ptc.py /tmp/sl-ptc-fixtures/iso100/manifest.json \
  --out /tmp/sl-ptc-100.json --csv /tmp/sl-ptc-100.csv
python3 tools/strategy/ptc.py /tmp/sl-ptc-fixtures/iso400/manifest.json \
  --out /tmp/sl-ptc-400.json
python3 -m unittest discover -s tools/strategy -p test_ptc.py -q
```

Use fresh output paths. The synthetic data use seeded Poisson shot noise, Gaussian temporal noise and a fixed spatial black pattern. Different ISO folders have different known four-site coefficients; `truth.json` is synthetic only. The analyzer reports observations from that synthetic input, not coefficients of any real phone.

For real captures, use the same schema with `dataset_kind: "native"` and the operator attestation `capture: "single-linear-bayer-native"`. This is only the manifest header and illustration of an individual pair; repeat for the required dark, train and holdout groups. Each pair uses the same aperture/shutter/mode/gain and light condition. `level` stays the same across independently repeated A/B at that level, not across classes; use separate matching dark group(s) when shutter changes.

```json
{
  "schema": "silverlab.ptc/1", "dataset_kind": "native",
  "capture": "single-linear-bayer-native",
  "module": "main-wide", "mode": "single-linear-bayer", "iso": 100,
  "gain_token": "fixed-gain-iso100", "roi": [512, 512, 384, 384],
  "pairs": [
    {"kind":"dark", "level":"dark-a", "exposure_seconds":0.01,
     "files":["captures/dark-A.dng","captures/dark-B.dng"]},
    {"kind":"train", "level":"flat-01", "exposure_seconds":0.01,
     "files":["captures/flat01-A.dng","captures/flat01-B.dng"]}
  ]
}
```

Native input must have compatible ISO and shutter tags and cannot use a known synthetic fixture identity. Metadata absence/unknown processing does not establish absence of processing; control the source yourself. JSON identifies sources by original-file and native-payload SHA-256 and camera model, not source filenames; there are no camera serial numbers, personal unit IDs, full paths or image payloads in the result.

## What the fit means

Compute each position of the 2×2 CFA separately (the two green sites are not averaged). At each level, subtract the matching dark pair mean from the mean of A and B. Estimate temporal variance as `Var(A-B)/2` with the difference re-centered and sample variance divisor `n-1`. Shared fixed spatial patterns cancel; this does not estimate PRNU, temporal correlations or dark current independently. Mask only digital clipping (zero or the declared white code). Reject any site/pair above 1% clipped or with >max(1 DN, 1% of net signal) in A/B means.

Fit `variance(DN²) = K(DN²/DN) × signal(DN) + O(DN²)` using dark and train levels only. Inverse squared observed level variance (floored at 1 DN²), scaled by pair count, supplies the weights. The gate requires positive slope and offset, at least max(64 DN, 15% of white−black) training span, measured flat level separation, R² ≥0.97, holdout median/max absolute relative error ≤15%/30%, and matching dark variance agreeing with the fitted intercept within 35%. JSON and CSV contain per-level residuals; JSON also contains pair mean drift, clipping fraction and per-site spread. The seeded within-level pair bootstrap reports conditional uncertainty only if at least three fit levels have repeated pairs. It is not an interval across different devices/temperature/gain modes.

With site range `W = white − black`, slope `S=K/W` and offset `O_norm=O/W²` express variance versus a unit-range signal. They are **not** directly the same as a vendor's processed/residual camera coefficients. The dark temporal RMS is in DN and includes quantization and shutter-dependent contributions. The fit deliberately leaves `electrons` null even with excellent holdout: [EMVA 1288 Linear, eq. 53](https://www.emva.org/wp-content/uploads/EMVA1288Linear_4.0Release.pdf#page=24) requires defensible quantization compensation for electron-domain dark noise; the 0.24 DN² flag indicates the low-floor regime, not a calibrated threshold for an arbitrary smartphone.

## How to read the app diagnostic

A supported explicit [DNG NoiseProfile](https://www.paulbourke.net/dataformats/dng/dng_spec_1_6_0_0.pdf#page=57) is normalized metadata: positive NoiseReductionApplied means **reported residual**; absent tag or exact 0/0 means **processing unknown**; documented zero means **reported**. Absent, malformed and unsupported structures are distinct. [Android Camera2](https://developer.android.com/reference/android/hardware/camera2/CaptureResult#SENSOR_NOISE_PROFILE) reports four CFA site pairs for a Bayer sensor. Per-frame coefficients from a stack's inputs do not describe the fused output. Android keeps its established rendering coefficients for ordinary supported DNG ordering/Camera2; a declared unsupported plane ordering cannot drive that RGB estimator. iOS reads original TIFF metadata, not demosaiced pixels or a [Core Image RAW noise-reduction setting](https://developer.apple.com/documentation/coreimage/cirawfilter). No renderer learns from these labels.

### Android: additional native SOF3 pair preflight

In Darkroom → RAW levels → Check PTC pair, use two separately selected native
Bayer Files originals. The app preflight also accepts one self-contained,
complete lossless JPEG SOF3 strip (12 or 16 bits) in a strictly validated
single-image CFA DNG with an even active-area origin. An uncompressed UInt16
original can be paired with this subset only when its native code scale and
the checked capture declarations match. The offline C05 fit/decoder above
has not changed. The app's established U16/U16 pair rules are unchanged.

Поддерживаемые форматы этой проверки Android: два исходных несжатых Bayer
UInt16 DNG либо одна проверенная полоса SOF3 12/16 бит в одном или обоих
кадрах при одинаковой шкале исходных DN и параметрах съёмки. Нечётное начало
ActiveArea, тайлы, внешние JPEG-таблицы, вычислительный RAW и неизвестное
шумоподавление не подходят. Данные именно той камеры и рабочего режима
предстоит подтвердить реальными съёмками.

The central 128×128 stored positions represent four separate native 64×64
CFA lattices, with no EXIF rotation. Pair means, signed drift and
Var(A−B)/2 use the same U16 clipping/masking rules as the original preflight.
Full ActiveArea native codes—not file/container bytes or only this central
patch—are compared for duplicate rejection. A complete SOF3 entropy stream
must also end at the declared EOI; correct leading/highlight/patch values
are not enough. The secondary original is read through one short-lived
positional descriptor, not through the renderer. No data is written and
nothing here estimates actual gain, read noise, electrons or dynamic range.
A real C05 fit still needs at least 18 distinct originals under the stated
one-shutter protocol: eight flat pairs (six training, two holdout) and one
dark pair; more shutter settings need additional appropriate dark pairs.

Reproducible synthetic control, not measuring a device:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/android_ptc_sof3_fixture.py /tmp/sl-c05-sof3
./gradlew :app:testDebugUnitTest --tests '*PtcPairReadoutTest' --tests '*PtcSof3PairTest'
```

### Pre-register a fixed-shutter series

Run before taking pictures, substituting the actual settings and an unused directory.

```sh
python3 tools/strategy/ptc_plan.py ./session --module main-wide --mode single-linear-bayer \
  --iso 100 --gain fixed-iso100 --seconds 0.01 --roi 512 512 384 384 --repeats 8
```

Use the filenames in draft.json, starting with the covered lens and then eight
increasing diffuse light levels. Levels 03 and 06 are withheld from fitting.
The planner neither operates the phone nor certifies the data. After verifying
the originals and conditions above, copy draft.json to manifest.json and add
the top-level capture attestation described above. Keep the original draft.

### Android SensorLab (debug builds only)

Launch the debug activity com.silverlab.film.SensorLab with explicit integer
extras iso, us (microseconds) and pairs (1–8). It requires the existing camera
permission. Confirm on screen. Logical camera 0 must support manual RAW.
Two warmups precede paired single exposures requested together with a nominal
100 ms minimum frame duration. No fusion. Check timestamps, physical module,
exposure and native CFA independently. Do not mix with other capture modes.
The private files/ptc-* folder contains numbered originals, metadata.tsv and a
complete marker. Use adb run-as with the debug package to archive each new
folder locally. Keep DNGs private. Run sensor_pairs.py on the directories for
the center [1792,1280,512,512] RGGB pilot on 4096×3072. This diagnostic does
not certify the dataset. Validate with ptc.py and matching closed-lens frames.
The pilot permits only the byte-exact optional identity WarpRectilinear in
OpcodeList3. For each flat and site, reject quadrant mean span greater than
max(2 DN, 10% of net signal) in either original. This engineering screen does
not rule out banding, hidden ISP processing or illumination changes.
