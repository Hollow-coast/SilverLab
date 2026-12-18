# Linear transmission from an existing D‑76 density negative

Open a valid `.slneg` in the existing SilverLab Files route, then use **Linear transmission · 16-bit PNG** in its density-negative viewer. Android saves in Downloads/SilverLab; iOS uses the system Files exporter. Ordinary RAW development and normal JPEG/PNG16/TIFF16 are separate. This button does not rerun D‑76 or apply density offsets, paper, scanner, grain, optics, a LUT or color correction.

The saved SLD1 payload contains an oriented top-left, row-major plane of modeled absolute diffuse visual optical density, including base and fog. The 8-bit light table and its bounded preview are not an export input. For each stored unsigned code `q`, the PNG sample is `floor(65535 × 10^(-4q/65535) + 0.5)` as one big-endian unsigned 16-bit value. `q=0 → 65535`, `q=65535 (D=4) → 7`, and the near-half reference case `q=25188 → 1901`. The existing SLD1 quantization means ideal exact D=1 or D=2 does not generally appear as such an input. Nothing is normalized to its own brightest or darkest pixel. Equal density payloads produce equal pixel samples regardless of exposure/time metadata.

File structure: PNG signature, IHDR 16-bit grayscale (color type 0, no alpha, no interlace), gAMA=100000, one zlib stream split across CRC-checked IDAT chunks, IEND. There is no sRGB, ICC, EXIF, source path, device text or other ancillary data. Image viewers may apply the display transfer to these linear samples; for analysis read the original 16-bit pixel codes. See [PNG Third Edition](https://www.w3.org/TR/png-3/) for the gAMA integer, row byte order, zlib framing and chunk structure.

## Lifetime, limits and errors

On both platforms the same accepted archive stays with the viewer. The payload is owned by the app; an iOS Files source is read from its original open descriptor before its security scope is released and is not externally memory mapped. Replacing or deleting the source document later cannot switch the export to a different image. Geometry is preserved at full stored width and height, up to 4096 pixels per axis and 12,000,000 samples. The payload occupies at most 24 MB, the lookup table 128 KiB, an encoding row at most 8193 bytes, plus bounded compression/output buffers. An independently rendered 8-bit preview never exceeds 1600 pixels on either axis; the encoder does not create a full-frame bitmap of the output data.

Android writes an unpublished MediaStore item and publishes only after the complete PNG finished, the stream closed, and cancellation was checked. Failures remove the unpublished item. iOS encodes on a background task to a uniquely named private stage; the FileDocument retains the staged file for the system exporter and the file is released on completion or cancellation. The viewer keeps its original state when an error is reported. Merely opening a negative does not save anything.

## Verifier

From the repository root, using synthetic test archives:

```sh
python3 tools/strategy/linear_transmission.py fixture /tmp/synthetic-all-codes.slneg
# Open and export on a tested app, then verify with:
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/linear_transmission.py verify \
  /tmp/synthetic-all-codes.slneg /tmp/silverlab-export.png
```

The verifier computes all 65,536 codes using 62-digit Decimal arithmetic and checks the exact pixels, row order, PNG CRCs, one framed zlib stream, and absence of extra chunks. The cross-platform contract compares SHA-256 of **decoded sample bytes**; the individual compressed PNG streams need not match. The Simulator regression programmatically writes the actual FileWrapper used by the exporter; it does not claim a manual Files picker gesture, a real iPhone, or an export to Photos. Conversion uses modeled diffuse D, not a calibration of real film, printer or scanner.
