"""Compare probe ARGB row dumps and JPEG readbacks for raw.pixls.us #4128."""
import sys
from pathlib import Path
import numpy as np
from PIL import Image

root = Path(sys.argv[1])
def read(tag, jpeg):
    if jpeg:
        return np.asarray(Image.open(root / (tag+'.jpg')).convert('RGB'))
    return np.fromfile(root / (tag+'.rgb'),dtype=np.uint8).reshape(3496,4656,4)[:,:,1:]

for jpeg in [False,True]:
    a,b = [read(tag,jpeg) for tag in ('GLES','VULKAN')]
    assert a.shape == b.shape == (3496,4656,3)
    assert a.std()>1 and b.std()>1
    diff = np.abs(a.astype(np.int16)-b)
    print('JPEG' if jpeg else 'ARGB',a.shape,'nonidentical',np.count_nonzero(diff.max(axis=2)),
          'max',diff.max(),'MAE',diff.mean(),'above 1',np.count_nonzero(diff.max(axis=2)>1))
