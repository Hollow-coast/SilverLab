# iOS Darkroom: consistent preview, loupe and JPEG orientation

Darkroom now displays and saves its normal 8-bit images in the same upright coordinates as the oriented RAW or bitmap. The full JPEG saved to Photos still uses the current shot and recipe, not the loupe. No recipe, camera setting, film model or JPEG quality has changed.

## Coordinate contract

CIRAWFilter or ImageIO first applies EXIF. When Core Image renders to the Metal texture, its row zero corresponds to the display bottom. Keep that optical/film coordinate system intact through all kernels: an input crop (x, y, width, height) from the top-left display becomes (x, 1−y−height, width, height) in the texture. CGImage receives top-first RGB8 rows after a single reversal, using one scratch row. This applies to both already-oriented bitmap fallback and Bayer RAW. There is no second EXIF transform after the render. JPEG uses the same upright CGImage and preserves the originally reported shutter and the HP5+ simulation note when present.

The M10 RGB16 color master already converts row order on its own, and remains byte-identical. An existing local .slneg or its linear Gray16 output must never be auto-rotated: encoded coordinates are authoritative for those files. Older iOS-generated virtual D‑76 negatives from RAW may themselves encode the older reversed row order. New iOS archives use the separately corrected [D-76 writer](D76_NEGATIVE.md); the wire format, display and previous files are unchanged.

## Reproduce

    swift tools/strategy/OrientationCheck.swift generate <directory>
    bash tools/strategy/simulator_smoke.sh <new-empty-directory>

The extra simulator launch uses synthetic Bayer orientations 1, 3, 6 and 8 plus an untagged PNG and an EXIF 6 JPEG with reported shutter metadata. It validates absolute asymmetric marks in the preview, full PNG and actual Photos encoder JPEG, then verifies off-center loupe placement and unchanged full export. The verifier decodes with ImageIO and does not share app orientation code. A separate Catalyst acceptance used Bayer and JPEG EXIF 1–8, untagged raster and Photos-like Data, and checked the original reported 10-second shutter and HP5+ simulation comment. It checked exact RGB16, Gray16, old SLD1 and that ordinary prior RGB8 samples change only by one row reversal. This does not establish behavior of a physical iPhone, Photos picker gestures, or a ProRAW capture; no personal photographs or devices are required.
