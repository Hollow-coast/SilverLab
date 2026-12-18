# iOS color print master · PNG16 sRGB

In Darkroom, open an eligible original Bayer RAW, choose Portra 400 or Vision3 500T in the positive view, then use **Export → Color PNG 16-bit · sRGB**. It saves to Files, not Photos. The sampled Endura and 2383 models, available analytic scanner/print settings, and a selected output LUT are used as in the current positive. JPEG to Photos remains separate. The monochrome [D-76 SLD1 archive](D76_NEGATIVE.md) and its linear Gray16 PNG are different products and are unchanged.

An eligible source is a single-shot Bayer capture confirmed by the camera API, or a Files DNG that matches the app’s bounded structural native-Bayer checks. This screening is not proof of a third-party file’s capture history. Photos-library input, a generic raster, ProRAW/LinearRAW, and recognized burst/processed RAW are not eligible. This export is deliberately limited to the tested color stocks and a full frame of up to 4,096 pixels on the longest side and 6 MP total. A larger frame is reduced without cropping or upscaling; the loupe does not enter the export. Existing JPEG/preview orientation is outside this change. The new master's absolute orientation was checked with independent asymmetric source marks, not just image dimensions or comparison to JPEG.

## Actual data path

- The current settings drive a fresh, full-frame native RAW decode to RGBA16Float via Core Image. The emulsion/print stage and optional separate post-sRGB LUT stage both write to **private RGBA16Unorm** textures. No preview, UIImage, 8-bit image, JPEG, or 8-bit intermediate feeds this writer. Metal verifies actual formats, successful command completion, and a 96×1 two-stage sentinel with exact, deliberately non-8-bit codewords before enabling export. A missing selected output LUT, unsupported target, incomplete GPU work, or staging error is not an 8-bit fallback.
- GPU readback uses 32 rows (~1 MiB aligned at width 4,096), yields big-endian RGB without alpha and writes upright top-first rows. Three simultaneous owned 8-byte-per-pixel working textures are up to 144 MB; Core Image decode and system/driver allocations are separate and can be larger. A full synthetic 6 MP run with post-LUT on local M3 Pro Catalyst recorded about 617 MB peak physical footprint / 147 MB max RSS: host measurements, **not** a handset guarantee. Real iPhone compatibility and performance require running the same export on that phone.
- The PNG is IHDR RGB/16 → sRGB (intent 0) → one framed zlib stream across IDAT chunks → IEND. It has no EXIF, GPS, camera path/name, or proprietary source payload. Values are sRGB encoded, **not** linear illumination or measured film density. Pixel depth is not a claim about sensor effective bits, measured optical materials or display accuracy.
- The completed private temporary file remains owned until the system Files copy has finished/cancelled. Preparation failures remove the temporary stream and create no user file. The renderer and original remain independent of the temporary file. A real low-memory process termination or an external Files provider is outside the local QA claim.

## Reproduce

    python3 -m unittest discover -s tools/strategy -p test_color16_master.py
    python3 tools/strategy/color16_master.py fixture /tmp/sl-color16-o6.dng --orientation 6
    # Import this DNG in Files, select Vision3 500T + Kodak 2383, set grain/halation to zero,
    # then save the PNG. The fixture-specific flags are not appropriate for arbitrary user photos.
    python3 tools/strategy/color16_master.py inspect /path/to/master.png --require-ramp --fixture-orientation 6
    # Requires an installed iPhone Simulator runtime with Metal:
    bash tools/strategy/simulator_smoke.sh /tmp/silverlab-new-empty-directory

The added simulator stage uses native synthetic Bayer orientations 1, 6 and 8; a production Darkroom preview and an independent PNG parser prove codeword precision, reject 8-bit promotion, and verify transfer metadata and absolute markers. It calls the production Files wrapper programmatically, checks the independent full frame after a loupe render and exercises a separate post-LUT and unchanged JPEG encoder without saving to Photos. It does not click Files or operate a physical camera.

Primary references: [Apple Metal Feature Set Tables](https://developer.apple.com/metal/Metal-Feature-Set-Tables.pdf), [RGBA16Unorm](https://developer.apple.com/documentation/metal/mtlpixelformat/rgba16unorm), [RGBA16Float](https://developer.apple.com/documentation/metal/mtlpixelformat/rgba16float), [PNG Specification](https://www.w3.org/TR/png-3/).
