# iOS: effective transmission profile D(x) from original Bayer DNG

In Darkroom, import the **original negative DNG from Files**. Open **RAW levels → Check transmission profile**. Select **open** (light on, film removed), then **dark** (light blocked), then **Measure transmission profile**. Use the same physical capture module, aperture/focus, framing, gain, shutter, temperature and stable illumination throughout. The app can compare declared metadata and code geometry, but cannot verify that physical setup. Photos “current”, ProRAW/linear RGB, rendered images and unverified layouts are not valid here. See the [Android protocol and meaning](ANDROID_DENSITY_PROFILE.md).

This diagnostic accepts strict uncompressed unsigned-16 linear Bayer, or one self-contained 12/16-bit lossless SOF3 strip in a native CFA DNG. The TIFF shape, exact original codes and terminal EOI must all pass. No external JPEG tables, multiple SOF3 strips, tiles, restarts, point transform, known transforms or undeclared noise reduction; this is not general DNG or handset compatibility. Mixing U16 and SOF3 is valid only on the same code scale with matching declared capture metadata. Storage depth never rescales the samples. The original negative bytes stay owned by their current import UUID. Each reference uses a read-only, regular positional descriptor inside one security-scoped, two-intent Files coordination; at most 128 MiB per source is admitted and a U16 reference reads only 64 spans of 254 bytes. A SOF3 reference makes one full entropy walk, using a strip-bounded 32 KiB positional cache and two predictor rows that can be reused for the other reference. No reference file is mapped or copied whole; only the 4096-site patches survive. An even SOF3 original shares one existing histogram/e-SFR proof per panel opening and waits for it, retaining a separate compact unadjusted G_R patch. An eligible odd-origin SOF3 original (up to 12 MP) reads its immutable Files snapshot on explicit request, without changing the old histogram/e-SFR refusal. The current source's UUID binds the patch; no partial proof is published. Paths and results are not written to recipes or exported. Closing, clearing, replacing a file or changing the original cancels the measurement; provider or format failures are refusals. Descriptor identity, size and nanosecond modification/change checks guard the read; they do not certify the physical capture.

The central 64×64 G_R lattice is fixed in **stored sensor axes**, regardless of EXIF; CFA and black-level phases start at the active-area origin, including an odd origin. The eight bands each contain 512 samples and are 16 native sensor pixels wide, not 16 µm. For each band, sum the original integer codes separately, subtract the dark sum once, then divide the resulting signal by the resulting open reference. Report D(x) = −log10(T), with exactly +0 for T = 1. This is not the mean of the pixel-wise logarithms. Any selected sample at or above the declared white, identical used G_R codes in two roles, or any out-of-range T invalidates the entire profile. Denominator <32 DN or signal <8 DN (band means after dark subtraction) also refuse the whole result. These are conservative numerical thresholds, not a signal-to-noise guarantee.

This is effective transmission in one declared capture chain’s G_R band, including base and fog. It is not physical densitometry, Callier Q, a fitted development/diffusion coefficient, or a calibrated distance. Ordinary rendering, PTC/e-SFR, JPEG, RGB16 and density archives do not use this diagnostic.

Portable verification (synthetic originals and an independent TIFF/Decimal oracle):

```sh
case_dir="$(mktemp -d)"
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_profile_fixture.py fixtures "$case_dir"
swiftc -swift-version 5 -D DEBUG -O -parse-as-library \
  ios/SilverLab/Engine/{PtcDngReader,PtcPairStats,DngDensityProfile,DensityProfileFiles,StrictBayerSOF3}.swift \
  tools/strategy/CheckDngDensityProfile.swift -o "$case_dir/check"
"$case_dir/check" "$case_dir"
```

For the independent SOF3 three-role fixture and parity/strict refusal checks:

```sh
case_dir="$(mktemp -d)"
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_sof3_fixture.py fixtures "$case_dir"
swiftc -swift-version 5 -D DEBUG -O -parse-as-library   ios/SilverLab/Engine/{BayerCodeLevels,StrictBayerSOF3,SlantedEdgeSFR,PtcDngReader,PtcPairStats,DngDensityProfile,DensityProfileFiles}.swift   tools/strategy/CheckSof3DensityProfile.swift -o "$case_dir/check"
"$case_dir/check" "$case_dir"
```

The DEBUG Simulator smoke opens the production panel programmatically after the production import and preview, checks a result and refusal with Vision and the independent oracle, and verifies close/reopen and byte-identical normal exports. This is not a manual Files tap, a Photos save or a measurement on a physical iPhone.
