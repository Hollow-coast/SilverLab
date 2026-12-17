# HP5 Plus: low-intensity reciprocity

**Research opt-in, off by default.** Darkroom → Ilford HP5 Plus → Settings → **HP5+ long-exposure reciprocity**. Not a camera shutter control and not a chemical push feature.

Source: [HARMAN / ILFORD, Film Reciprocity Failure Compensation, Dec 2023, page 1](https://www.ilfordphoto.com/wp/wp-content/uploads/2024/05/Reciprocity-Failure-Compensation-v2.pdf#page=1). Original PDF SHA-256 `aa353153987f6ddaf40c8e47fc2ef17cafcd02bdb97cda0564c34fed98fa4c2e`; the PDF is not bundled.

## Two different uses of the same law

1. **Metering before a real film exposure.** Enter the *metered* time Tm in seconds. At Tm ≤1 s use the same duration; above it, HARMAN's HP5+ factor p=1.31 gives actual recommended shutter Tc = (Tm / 1 s)^p × 1 s. Example: metered 10 s → film recommendation about 20.417 s. The calculator only shows a number; it does not drive the phone camera or change a developed frame.
2. **An already recorded one-shot image.** Given its *actual* integration time Ta, the model uses equivalent metered exposure time Teq = (Ta / 1 s)^(1/p) × 1 s. Apply ΔEV = log₂(Teq/Ta) to film exposure **before** H&D, never as positive compensation or chemical push. Actual 10 s → Teq 5.799076 s, ΔEV −0.786105. Actual 0.5 s and 1 s give exactly 0 EV. Treat the scene as steady over that time.

| Metered | Film recommendation |
|---:|---:|
| 10 s | 20.417379 s |
| 30 s | 86.105094 s |
| 60 s | 213.490295 s |

Pilot limits: metered (0,60] s and actual (0,213.4902953308954] s. These are engineering boundaries, not HARMAN's limits. Outside the pilot, nonpositive, missing, nonfinite and contradictory input keep the effect inactive; do not clamp them to an active boundary. The datasheet cautions about contrast change with long exposures. This implementation is only a first-order exposure loss; it does not model local changes in contrast, grain, spectrum, latent image duration or tank chemistry. It does not calibrate an Absolute lux·second exposure of any phone.

## Which time to trust

- Native Camera2 single Bayer and checked AVFoundation native Bayer use the original capture exposure time if available. A request alone is not sufficient evidence of the delivered iOS raw pixel format; absence of a raw pixel buffer requires matching CFA/DNG structure. No automatic application for Apple ProRAW, LinearRaw, JPEG, burst stacks or unverified imports.
- Classic DNG with one plausible CFA RAW and no known computational/stack marker can be **manually confirmed** as a single exposure. EXIF is shown as a report, not proof. With a verified one-shot source whose EXIF is absent, an explicitly assumed time may be supplied. Assumptions apply only to the current frame and are cleared on changing the frame; known stacks cannot override via this form. Some computational crops can hide their processing, so the UI never automatically trusts imported timing.
- Android .slrecipe v4 carries only the optional HP5+ model switch, not a frame duration. v1/v2/v3 continue to behave as before. A non-HP5 stock never uses this law. Measured shutter metadata is preserved; EXIF `ExposureTime` is not replaced with Teq or with the user's assumption. Reproducing exported settings uses the separate HP5 correction field (source, Ta, Teq, ΔEV). Old scanner/LUTs are left in their usual position: the HP5 loss is not used a second time to index an exposure-dependent output LUT.

## Test with no personal data

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
out=/tmp/silverlab-hp5-fixtures
python3 tools/strategy/hp5_fixture.py "$out"
tmp=$(mktemp -d)
cp tools/strategy/Hp5MetadataCheck.swift "$tmp/main.swift"
swiftc -O ios/SilverLab/Engine/Hp5Reciprocity.swift "$tmp/main.swift" -o "$tmp/check"
"$tmp/check" "$out"
# Use an installed iOS runtime for the full app fixture flow.
bash tools/strategy/simulator_smoke.sh /tmp/new-empty-hp5-smoke
```

The seven fixtures share precisely the same RGGB mosaic: 0.5 s, 1 s, 10 s, no tag, malformed rational, a known merged marker, and 214 s. The smoke checks that an unconfirmed imported 10 s frame stays unchanged, then confirms it and compares the output byte for byte to the same Bayer DNG with the HP5 model off and −0.786105 EV in the scene editor. Final pixels must differ from the uncorrected frame. Use the Darkroom PNG16 path on Android to compare the 12 central steps. Output encoding/quantization is separate from the model comparison.

**Remaining scientific acceptance:** one HP5+ batch, registered step wedge under constant illumination, valid short exposures and paired long exposures 10/30/60 s, same process/temperature/agitation, calibrated linear scans and repeatability based on independent frames or rolls. Confirm which density range is reliable and whether corrected runs approach a short-exposure reference to about ±0.10 D in the midtones; publish residuals and note any extra contrast. No physical test or matching to a specific emulsion batch is implied.

