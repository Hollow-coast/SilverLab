# Per-original RMS48 field

The optional T-Max 100 and Velvia 50 (zero push/pull) 48 µm grain setting assigns a different phase set to each **verified original RAW container**. The same bytes under another filename choose the same phases. Reopening the original, changing preview resolution, using the loupe, or exporting does not generate a new texture. Changing the DNG bytes, even an inert trailer or metadata, may change the texture; this is original-container identity, not optical or demosaiced-pixel identity.

## Supported inputs and privacy

- Android: a supported native Bayer DNG file on the existing byte-read path, or the successful bounded native Camera2 single-shot DNG write (the digest is calculated in the existing write, not with another disk read). The single-shot path uses the same final bytes as a later import of that unmodified DNG. Invalid/unsupported native RAW, a merged Burst, bitmap/JPEG and other inputs without trusted original bytes keep the existing fixed field. Nothing changes in their import or ordinary rendering.
- iOS: an accepted native Bayer DNG from the Files URL, or the native single-shot Apple Bayer RAW file representation already returned by AVFoundation. A Photos rendition delivered as `.current` is **not** verified original data just because it decodes as RAW; it keeps the fixed field. ProRAW/processed RAW, bitmaps, generated previews, unsupported/unknown inputs, and anything without an accepted original keep the historical phases.
- Original hashing runs once per accepted frame (up to 160 MiB) off the UI thread, before repeated renders. Only the 32 transient Float values go to the GPU. The digest and the phases are not added to EXIF, filenames, logs, telemetry, recipes, or the density archive. Enabling the model uses the existing grain selector. The Android loupe indicates RMS 48 µm rather than claiming Monte Carlo rays for this field.

## Version 1 ABI

Let `S = SHA256(original bytes)`. For zero-based wave index i = 0…31, take the first three bytes of `SHA256(ASCII("silverlab-rms48-phase-v1") || 0x00 || S || UInt8(i))` as an unsigned big-endian integer q. Set the phase to `Float32(2π q / 16777216)` (one final rounding). The shader phase block is eight packed `vec4`/`float4` groups, in ascending index order (128 bytes). GLES uses a dedicated uniform array plus a version switch; Vulkan appends the vectors (offset 64) and version (offset 192) to the existing grain uniform prefix. Metal adds a separate RMS48 entry point with the phase block at buffer 2; legacy buffers and the paper entry point retain their existing arguments.

The generated GLES/MSL code shares `grain48.py`. Each phase replaces only the phase argument of the corresponding sine. Spatial frequencies, amplitudes, finite rectangular pixel integration (sinc), density envelope, original film coordinates, and previously documented source reference points are unchanged. Other grain modes, D‑76 reference bypass, optics, paper and the .slneg format are separate. No persistence format is added.

For V1 only, the generated shader evaluates sine and the sinc numerator using split-π reduction and a degree-11 odd polynomial on ±π/2. This avoids the larger builtin sine error observed in the software Android emulator at nominal FP32, without changing the underlying function, coefficients or historical shader path. The analytic polynomial remainder is below 5.7×10⁻⁸ before Float32 arithmetic; that is not a bound on the complete field. Inputs outside the reduction range use the shader's builtin. For the separate driver context, see [SwiftShader's own approximation notes](https://swiftshader.googlesource.com/SwiftShader/+/294733f80573b3cec66a166217ff3eb3357028f2); this does not identify the emulator build revision.

## Numerical checks and limits

From the repository root on macOS with Apple Metal:

```sh
python3 tools/strategy/grain48.py --check
bash tools/strategy/check_rms48_phases.sh
bash tools/strategy/check_metal.sh
```

The Python oracle builds six deterministic synthetic DNGs (five byte identities), computes the phase bits with hashlib, evaluates the continuous field in Double, and integrates each wave analytically over a 48 µm circular aperture. The Swift probe compiles the production MSL and checks 3,456 independent positions and footprints (including edges/strip-independent frame geometry) against those oracle values. Preregistered numerical limits: normalized FP32 full-span max 0.020 and RMSE 0.003, near-origin (first millimetre on both axes) max 0.001; independent Android Half residual max 0.0002 D and RMSE 0.00005 D for up to 0.010 D amplitude on raw pre-H&D test output. Existing GLES/Vulkan transport separately rounds residuals at 1/4096 D; a sub-LSB numerical difference at a bin edge may move the rounded code by one. Do not apply the prequantization threshold to that discrete delivery stage or infer device-wide tolerances from an emulator.

The finite 36×24 mm synthetic ensemble uses 16 predefined container seeds and 8192 Halton positions per seed. The acceptance band for the mean normalized 48 µm-aperture RMS is ±5 percent around one. The analytical RMS from the published model weights is effectively one; finite-window RMS varies by phase. This verifies the model's numerical normalization, not the accuracy of a physical film batch, an NPS bin, crystal distribution, chroma covariance, or phone/scanner calibration. The general distinction between spectral control and a procedural realization is discussed in [Lagae et al.](https://graphics.cs.kuleuven.be/publications/LLDD09PNSGC/); SilverLab does not implement their Gabor noise algorithm.
