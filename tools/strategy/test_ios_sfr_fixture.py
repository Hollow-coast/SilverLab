"""Independent C08 plus Bayer geometry contract for the iOS hosted fixtures."""
import copy
import hashlib
import tempfile
import unittest
from pathlib import Path

from ios_sfr_fixture import MODES, SIDE, WHITE, X0, Y0, make, verify
from ptc_dng import NativeDng


class IOSSlantedEdgeFixtureTest(unittest.TestCase):
    def test_real_source_layout_and_diagnostic_guards(self):
        with tempfile.TemporaryDirectory() as folder:
            f=Path(folder)/"known.dng"
            for mode in MODES:
                data,expected=make(mode)
                f.write_bytes(data)
                self.assertEqual(hashlib.sha256(data).hexdigest(),expected["originalSHA256"])
                p=expected["visible"]
                if mode in ("black","flat"):
                    self.assertEqual(p["state"],"refused")
                    self.assertEqual(p["reason"],"levels" if mode=="black" else "contrast")
                    continue
                r=p["roi"]
                self.assertEqual(r["xy"],[X0,Y0])
                self.assertEqual(r["white"],WHITE)
                self.assertEqual(p["state"],"ready")
                with NativeDng(f) as reader:
                    values=[q for y in range(r["sample"][1],r["sample"][1]+SIDE*2,2)
                            for q in reader.row(y,X0,SIDE*2)[r["sample"][0]-X0::2]]
                    self.assertEqual(len(values),SIDE*SIDE)
                    raw=b"".join(q.to_bytes(2,"big") for q in values)
                self.assertEqual(hashlib.sha256(raw).hexdigest(),expected["activeWordSHA256"])
                self.assertEqual(len(p["curve"]),251)
                if mode=="vertical":
                    self.assertIsNotNone(p["sfr10"])
                else:
                    self.assertIsNone(p["sfr10"])
                    self.assertEqual(p["axis"],"near_horizontal")

    def test_visible_simulator_contract_rejects_mismatch_not_just_presence(self):
        for mode in MODES:
            _,expected=make(mode)
            ledger={mode:expected}
            r=copy.deepcopy(expected["visible"])
            self.assertEqual(verify(ledger,r,expected["originalSHA256"],mode),expected["nativeRender"])
            with self.assertRaises(AssertionError):
                verify(ledger,r,"0"*64,mode)
            if r["state"]=="ready":
                r["curve"][127]+=0.001
            else:
                r["reason"]="source"
            with self.assertRaises(AssertionError):
                verify(ledger,r,expected["originalSHA256"],mode)
