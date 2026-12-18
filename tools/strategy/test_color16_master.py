from array import array
import struct
import unittest
import zlib

from color16_master import H, W, fixture_fiducials, inspect


def chunk(tag, payload):
    return struct.pack(">I",len(payload))+tag+payload+struct.pack(">I",zlib.crc32(payload,zlib.crc32(tag)))


def png(payload, tag=b"sRGB", body=b"\0", bits=16, c=2, extra=b""):
    return (b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",2,1,bits,c,0,0,0))+
            chunk(tag,body)+extra+chunk(b"IDAT",payload)+chunk(b"IEND",b""))


class ColorMasterContract(unittest.TestCase):
    def setUp(self):
        self.rows=b"\0"+struct.pack(">6H",5,257,6640,23,0,65535)
        self.z=zlib.compress(self.rows)

    def reject(self, packet):
        with self.assertRaises((ValueError,zlib.error)):
            inspect(packet)

    def test_color_codes_in_network_byte_order(self):
        a=inspect(png(self.z))
        self.assertEqual((a["width"],a["height"],a["samples"],a["not_8bit_promoted"]),(2,1,6,3))
        self.assertEqual(a["min_rgb"],[5,0,6640])
        self.assertEqual(a["max_rgb"],[23,257,65535])

    def test_reject_gray_wrong_transfer_wrong_precision_and_metadata(self):
        self.reject(png(self.z,c=0))
        self.reject(png(self.z,bits=8))
        self.reject(png(self.z,tag=b"gAMA",body=struct.pack(">I",100000)))
        self.reject(png(self.z,extra=chunk(b"eXIf",b"synthetic-extra-forbidden")))

    def test_actual_absolute_marker_gate_rejects_vertical_flip(self):
        for o in (1,6,8):
            with self.subTest(orientation=o):
                w,h=(W,H) if o==1 else (H,W)
                img=array("H",[6000])*(w*h*3)
                # Points from the independently specified source → EXIF transform.
                for u,v in {1:((.125,.145),(.865,.715)),
                            6:((.855,.125),(.285,.865)),
                            8:((.145,.875),(.715,.135))}[o]:
                    x,y=int(u*w),int(v*h)
                    for dx,dy in ((0,0),(1,0),(-1,0),(0,1),(0,-1)):
                        img[((y+dy)*w+x+dx)*3]=13500
                self.assertEqual(fixture_fiducials(img,w,h,o)["exif_orientation"],o)
                flipped=array("H")
                for y in range(h-1,-1,-1):
                    flipped.extend(img[3*y*w:3*(y+1)*w])
                with self.assertRaisesRegex(ValueError,"vertically mirrored"):
                    fixture_fiducials(flipped,w,h,o)

    def test_reject_crc_partial_and_unframed_deflate(self):
        self.reject(png(self.z[2:-4]))
        self.reject(png(self.z+self.z))
        self.reject(png(self.z)[:-1])
        b=bytearray(png(self.z));b[-1]^=0x80
        self.reject(bytes(b))


if __name__=="__main__":
    unittest.main()
