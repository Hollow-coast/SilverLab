#!/usr/bin/env python3
"""Synthetic Bayer DNGs for HP5 input metadata QA. Stdlib, no photos/tools needed."""
import argparse
from pathlib import Path
import struct

W,H=384,256
BLACK,WHITE=64,4095
LEVELS=(.0025,.005,.0125,.025,.045,.075,.125,.18,.25,.36,.55,.80)
FIXTURES={'half-second':((1,2),False),'one-second':((1,1),False),
          'ten-seconds':((10,1),False),'missing':(None,False),
          'invalid-exif':((5,0),False),'multi':((10,1),True),'too-long':((214,1),False)}

def make(exposure,burst):
    buf=bytearray(b'II*\0\0\0\0\0')
    def add(value):
        if len(buf)%2: buf.append(0)
        o=len(buf);buf.extend(value);return o
    pixels=struct.pack('<'+'H'*W,*[round(BLACK+(WHITE-BLACK)*LEVELS[x//32]) for x in range(W)])*H
    def sr(value):return (3,1,struct.pack('<H',value))
    def lng(value):return (4,1,struct.pack('<I',value))
    def by(*value):return (1,len(value),bytes(value))
    def ss(value):
        b=value.encode('ascii')+b'\0';return (2,len(b),b)
    def rr(values,signed=False):
        return (10 if signed else 5,len(values),b''.join(struct.pack('<ii' if signed else '<II',a,b) for a,b in values))
    def ifd(entries):
        e=[]
        for tag,(type_,count,data) in sorted(entries.items()):
            pointer=struct.pack('<I',add(data)) if len(data)>4 else data.ljust(4,b'\0')
            e.append(struct.pack('<HHI',tag,type_,count)+pointer)
        return add(struct.pack('<H',len(e))+b''.join(e)+b'\0\0\0\0')
    model='Synthetic Burst 6x RAW' if burst else 'Synthetic HP5 QA Bayer'
    tags={
        254:lng(0),256:lng(W),257:lng(H),258:sr(16),259:sr(1),262:sr(32803),
        270:ss(model),271:ss('Synthetic QA'),272:ss(model),273:lng(0),274:sr(1),277:sr(1),
        278:lng(H),279:lng(len(pixels)),284:sr(1),
        33421:(3,2,struct.pack('<HH',2,2)),33422:by(0,1,1,2),
        50706:by(1,4,0,0),50707:by(1,1,0,0),50708:ss('Synthetic Bayer QA 384'),
        50714:sr(BLACK),50717:lng(WHITE),
        # XYZ to a synthetic linear-sRGB/D65 camera. No claim about actual sensors.
        50721:rr([(32406,10000),(-15372,10000),(-4986,10000),(-9689,10000),
                  (18758,10000),(415,10000),(557,10000),(-2040,10000),(10570,10000)],True),
        50728:rr([(1,1)]*3),50778:sr(21)
    }
    if exposure is not None:tags[34665]=lng(ifd({33434:rr([exposure]),34855:sr(400)}))
    main=ifd(tags)
    struct.pack_into('<I',buf,4,main)
    strip=add(pixels)
    struct.pack_into('<I',buf,main+2+12*sorted(tags).index(273)+8,strip)
    return buf

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('out',type=Path)
    p.add_argument('--single',choices=FIXTURES)
    args=p.parse_args()
    args.out.mkdir(parents=True,exist_ok=True)
    for name,params in FIXTURES.items():
        if args.single is None or name==args.single:
            (args.out/('hp5-'+name+'.dng')).write_bytes(make(*params))

if __name__=='__main__':
    main()

