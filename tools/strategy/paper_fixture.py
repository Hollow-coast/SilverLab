#!/usr/bin/env python3
"""Write a small synthetic native RGGB exposure/color patch DNG for iOS Darkroom."""
import struct
import sys
from pathlib import Path
from hp5_fixture import W,H,BLACK,WHITE,LEVELS,make

def write(path):
    data=make((1,100),False)
    # The shared synthetic DNG writer emits a single uncompressed 16-bit strip.
    assert data[:4]==b"II*\0"
    ifd=struct.unpack_from("<I",data,4)[0]
    entries={tag:(kind,count,p) for tag,kind,count,p in
             (struct.unpack_from("<HHII",data,ifd+2+12*i)
              for i in range(struct.unpack_from("<H",data,ifd)[0]))}
    kind,count,strip=entries[273]
    assert kind==4 and count==1 and strip+W*H*2==len(data)
    # Each band uses the same known shutter, a different synthetic CFA color ratio,
    # and varied exposures. A room/film/camera calibration is not implied.
    colors=[(1,1,1),(1.27,.89,.53),(.65,1.09,.72),(.58,.88,1.28)]
    for y in range(H):
        c=colors[y//(H//len(colors))]
        for x in range(W):
            r=c[(0,1,1,2)[(y%2)*2+x%2]]
            patch=LEVELS[x//32]*(.78+.22*y/(H-1))
            v=min(.95,patch*r)
            struct.pack_into("<H",data,strip+2*(W*y+x),round(BLACK+(WHITE-BLACK)*v))
    path.write_bytes(data)

if __name__=="__main__":
    write(Path(sys.argv[1]))
