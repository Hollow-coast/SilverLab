"""Locate signed Vulkan minus GLES master differences without quantizing."""
import csv
from pathlib import Path
import sys
import numpy as np
import tifffile

root = Path(sys.argv[1])
a, b = [tifffile.imread(root / f"{tag}.tif") for tag in ("VULKAN", "GLES")]
if a.shape != b.shape or a.ndim != 3 or a.shape[-1] != 3 or a.dtype != b.dtype or a.dtype != np.uint16:
    raise ValueError("Expected matching RGB16 masters")
y, x = np.where(np.any(a != b, axis=2))
diff = a[y, x].astype(np.int32) - b[y, x]
out = csv.writer(sys.stdout)
out.writerow(["x", "y", "delta_r", "delta_g", "delta_b"])
out.writerows(zip(x, y, *diff.T))
print("pixels", len(x), "rows", len(set(y)), "columns", len(set(x)),
      "positive RGB", (diff > 0).sum(axis=0), "negative RGB", (diff < 0).sum(axis=0),
      "peak RGB", np.abs(diff).max(axis=0, initial=0), file=sys.stderr)
