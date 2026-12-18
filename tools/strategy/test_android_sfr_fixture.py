"""Check portable C08 references for the actual Android Bayer SFR fixture path."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from android_sfr_fixture import BLACK, LAYOUTS, SIDE, WHITE, expected_origin, make
from ptc_dng import NativeDng
from slanted_edge import pgm, sfr


class AndroidSfrFixtureTest(unittest.TestCase):
    def test_true_effective_roi_cfa_axes_and_independent_sfr(self):
        with tempfile.TemporaryDirectory() as tmp:
            q=Path(tmp)
            make(q)
            ledger=json.loads((q/"oracle.json").read_text())
            for name in ("rggb-o1","grbg-o6","gbrg-o8","bggr-o6","sharp"):
                e=ledger[name]
                meta=e["roi"]
                x,y=expected_origin()
                cfa=LAYOUTS[meta["cfa"]]
                i=next(k for k in range(4) if cfa[k]==1 and 0 in cfa[k//2*2:k//2*2+2])
                self.assertEqual(meta["origin"],[x,y])
                self.assertEqual(meta["index"],i)
                self.assertEqual(meta["sample"],[x+i%2,y+i//2])
                self.assertEqual(meta["black"],BLACK[i])
                b=(q/f"{name}.pgm").read_bytes()
                with NativeDng(q/f"{name}.dng") as d:
                    self.assertEqual(d.metadata.white,WHITE)
                    values=[v for dy in range(SIDE) for v in d.row(y+i//2+2*dy,x,2*SIDE)[i%2::2]]
                raster=b"".join(v.to_bytes(2,"big") for v in values)
                self.assertEqual(b[-len(raster):],raster)
                self.assertEqual(hashlib.sha256(raster).hexdigest(),e["wordSHA"])
                r=sfr(pgm(b)[0],e["reference"]["edge_fit"]["orientation"])
                self.assertAlmostEqual(r["mtf50"]["cycles_per_pixel"],e["truth50"],delta=.01)
                self.assertEqual(r["curve"][-1],tuple(e["reference"]["curve"][-1]))
            self.assertIsNone(ledger["sharp"]["reference"]["mtf10"]["cycles_per_pixel"])
            reduced=ledger["reduced-band"]["reference"]
            self.assertEqual(reduced["usable_max_cycles_per_pixel"],.4)
            self.assertIsNone(reduced["mtf10"]["cycles_per_pixel"])
            for name in ("nr-absent","nr-applied","opcode","sequence","enhance","compressed"):
                self.assertEqual(ledger[name]["classification"],"source")
