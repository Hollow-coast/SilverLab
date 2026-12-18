# iOS: effective transmission profile D(x) from original Bayer DNG

In Darkroom, import the **original negative DNG from Files**. Open **RAW levels → Check transmission profile**. Select **open** (light on, film removed), then **dark** (light blocked), then **Measure transmission profile**. Use the same physical capture module, aperture/focus, framing, gain, shutter, temperature and stable illumination throughout. The app can compare declared metadata and code geometry, but cannot verify that physical setup. Photos “current”, ProRAW/linear RGB, rendered images, SOF3, and unverified layouts are not valid here. See the [Android protocol and meaning](ANDROID_DENSITY_PROFILE.md).

Only the strict unsigned-16, uncompressed, linear Bayer strip layout is accepted. The original negative bytes stay owned by their current import UUID. Each reference uses a read-only, regular positional descriptor inside one security-scoped, two-intent Files coordination; at most 128 MiB per source is admitted and only 64 spans of 254 bytes per reference are read from the raster. The diagnostic keeps three 4096-code G_R crops, not full reference planes. Paths and results are not written to recipes or exported. Closing, clearing, replacing a file or changing the original cancels the measurement; provider or format failures are refusals. Descriptor identity, size and nanosecond modification/change checks guard the read; they do not certify the physical capture.

The central 64×64 G_R lattice is fixed in **stored sensor axes**, regardless of EXIF; CFA and black-level phases start at the active-area origin, including an odd origin. The eight bands each contain 512 samples and are 16 native sensor pixels wide, not 16 µm. For each band, sum the original integer codes separately, subtract the dark sum once, then divide the resulting signal by the resulting open reference. Report D(x) = −log10(T), with exactly +0 for T = 1. This is not the mean of the pixel-wise logarithms. Any selected sample at or above the declared white, identical used G_R codes in two roles, or any out-of-range T invalidates the entire profile. Denominator <32 DN or signal <8 DN (band means after dark subtraction) also refuse the whole result. These are conservative numerical thresholds, not a signal-to-noise guarantee.

This is effective transmission in one declared capture chain’s G_R band, including base and fog. It is not physical densitometry, Callier Q, a fitted development/diffusion coefficient, or a calibrated distance. Ordinary rendering, PTC/e-SFR, JPEG, RGB16 and density archives do not use this diagnostic.

Portable verification (synthetic originals and an independent TIFF/Decimal oracle):

```sh
case_dir="$(mktemp -d)"
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_profile_fixture.py fixtures "$case_dir"
swiftc -swift-version 5 -D DEBUG -O -parse-as-library \
  ios/SilverLab/Engine/{PtcDngReader,PtcPairStats,DngDensityProfile,DensityProfileFiles}.swift \
  tools/strategy/CheckDngDensityProfile.swift -o "$case_dir/check"
"$case_dir/check" "$case_dir"
```

The DEBUG Simulator smoke opens the production panel programmatically after the production import and preview, checks a result and refusal with Vision and the independent oracle, and verifies close/reopen and byte-identical normal exports. This is not a manual Files tap, a Photos save or a measurement on a physical iPhone.
