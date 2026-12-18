import struct
import tempfile
import unittest
from pathlib import Path

from d76_archive_orientation import H, ORIENTATION, W, fixture, inspect
from negative_wire import encode


class D76ArchiveOrientationCheck(unittest.TestCase):
    @staticmethod
    def archive(o,flip=False,ev=-333):
        w,h=(W,H) if o<5 else (H,W)
        d=[1.10]*(w*h)
        for (u,v),code in (((.16,.18),2.1),((.81,.81),.28)):
            x,y=ORIENTATION[o](u,v)
            if flip:y=1-y
            ix,iy=int(x*w),int(y*h)
            for j in range(iy-4,iy+5):
                for i in range(ix-4,ix+5):
                    d[j*w+i]=code
        return encode(w,h,875,ev,d)

    def test_all_eight_absolute_orientations_and_single_axis_negative(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/"qa.slneg"
            for o in range(1,9):
                p.write_bytes(self.archive(o))
                d=inspect(p,o)
                self.assertAlmostEqual(d["stored_D_delta"][0],1,places=3)
                self.assertAlmostEqual(d["stored_D_delta"][1],-.82,places=3)
                p.write_bytes(self.archive(o,True))   # valid header and CRC, wrong coordinates
                with self.assertRaisesRegex(ValueError,"missing or reversed"):
                    inspect(p,o)

    def test_valid_crc_alone_does_not_allow_wrong_settings_or_dimensions(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/"qa.slneg"
            p.write_bytes(self.archive(1,ev=-331))
            with self.assertRaisesRegex(ValueError,"parameters"):
                inspect(p,1)
            p.write_bytes(self.archive(6))
            with self.assertRaisesRegex(ValueError,"shape"):
                inspect(p,1)

    def test_native_fixture_changes_only_orientation_across_rotations(self):
        with tempfile.TemporaryDirectory() as tmp:
            a,b=Path(tmp)/"o1.dng",Path(tmp)/"o8.dng"
            fixture(a,1)
            fixture(b,8)
            x,y=a.read_bytes(),b.read_bytes()
            self.assertEqual(len(x),len(y))
            self.assertEqual(x[:4],b"II*\0")
            changes=[i for i,(p,q) in enumerate(zip(x,y)) if p!=q]
            self.assertEqual(len(changes),1)
            self.assertEqual(struct.unpack_from("<HHI",x,changes[0]-8),(274,3,1))
            self.assertEqual((x[changes[0]],y[changes[0]]),(1,8))


if __name__=="__main__":
    unittest.main()
