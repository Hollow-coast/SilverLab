from hashlib import sha256
from struct import pack_into
from unittest import TestCase
import zlib
import negative_wire as wire

class WireTests(TestCase):
    def setUp(self):
        self.good=wire.fixture()

    @staticmethod
    def change(good, offset, typ, value, checksum=True):
        b=bytearray(good)
        pack_into("<"+typ,b,offset,value)
        if checksum:
            pack_into("<I",b,60,zlib.crc32(b[64:],zlib.crc32(b[:60])))
        return b

    def test_golden_row_seams(self):
        w,h,t,ev,d=wire.decode(self.good)
        self.assertEqual((w,h,t,ev),(7,517,875,-333))
        for row in (0,1,127,128,255,256,516):
            code=int.from_bytes(d[2*(7*row+1):2*(7*row+1)+2],"little")
            self.assertEqual(code,wire.quantize(.5+(row%257)/256))
        self.assertGreater(wire.statistics(self.good)["max_D"],3.9)

    def test_quantization_and_fog(self):
        for x in (0,2/65535,0.231,1.001,1.55555,2,3.92,4):
            val=wire.quantize(x)*4/65535
            self.assertLessEqual(abs(val-x),2/65535+1e-15)
        for x in (float("nan"),float("inf"),-.001,4.0001):
            with self.assertRaises(ValueError):
                wire.quantize(x)
        for x in (.23,1.0,2.0):
            self.assertGreater(x,0)
            self.assertLess(10**(-x),1)

    def test_hard_boundaries_even_with_recomputed_crc(self):
        cases=[(0,"I",0),(4,"H",2),(6,"H",7),(8,"I",0),(8,"I",4097),(8,"I",2**32-1),
               (12,"I",0),(16,"H",599),(16,"H",1001),(18,"h",2001),(20,"i",-2501),(20,"i",2501),
               (24,"I",0),(28,"B",0)]
        bad=[self.change(self.good,a,b,c) for a,b,c in cases]
        large=self.change(self.change(self.good,8,"I",4096),12,"I",4096)
        bad += [self.good[:-1],self.good+b"0",b"SLD1",large]
        for i,value in enumerate(bad):
            with self.subTest(i=i),self.assertRaises(ValueError):
                wire.decode(value)

    def test_crc_includes_pixels_and_metadata(self):
        for offset,fmt,val in ((20,"i",1),(128,"B",253)):
            changed=self.change(self.good,offset,fmt,val,False)
            with self.assertRaises(ValueError):
                wire.decode(changed)
        self.assertEqual(len(sha256(self.good).digest()),32)
