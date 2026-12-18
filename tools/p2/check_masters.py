"""Validate the --ez masters probe outputs. Requires numpy, pypng, tifffile and Pillow."""
from pathlib import Path
import sys
import numpy as np
from PIL import Image
import png
import tifffile

root = Path(sys.argv[1])
def read(tag):
    w,h,rows,info = png.Reader(filename=str(root/(tag+'.png'))).read()
    assert info['bitdepth']==16 and info['planes']==3 and (w,h)==(4656,3496)
    data = np.vstack([np.asarray(row,dtype=np.uint16) for row in rows]).reshape(h,w,3)
    tiff = tifffile.imread(root/(tag+'.tif'))
    assert tiff.dtype==np.uint16 and np.array_equal(data,tiff), tag
    levels = len(np.unique(data[::8,::8]))
    assert levels>256 and np.any(data%257)
    print(tag,'PNG16 == TIFF16',data.shape,'sampled levels',levels)
    return data

def compare(name,a,b):
    diff = np.abs(a.astype(np.int32)-b)
    print(name,'pixels differing',np.count_nonzero(diff.max(axis=2)), 'max',diff.max(),'MAE',diff.mean())

compare('RGB16',read('VULKAN'),read('GLES'))
for stock in ['tmax100','velvia50']:
    frames = [np.asarray(Image.open(root/(tag+'-'+stock+'.png')).convert('RGB')) for tag in ('VULKAN','GLES')]
    assert all(f.std()>1 for f in frames)
    compare(stock,*frames)
data = (root/'GLES.slneg').read_bytes()
assert data.startswith(b'SLD1') and data==(root/'VULKAN.slneg').read_bytes()
print('D76: identical archive bytes',len(data))
