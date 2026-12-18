"""Portable verifier controls, independent of Swift and Core Image."""
import json
from pathlib import Path
import struct
import tempfile
import unittest

from ios_raw_code_fixture import MODES, fixture, verify


class IOSRawCodeFixtureTest(unittest.TestCase):
    def test_ifd_metadata_precedes_raster_and_code_width_is_different_from_preview(self):
        for mode in MODES:
            data, report=fixture(mode)
            fmt=">" if mode=="bggr" else "<"
            self.assertEqual(data[:2],b"MM" if mode=="bggr" else b"II")
            loc=struct.unpack_from(fmt+"I",data,4)[0]
            self.assertEqual(loc,8)
            count=struct.unpack_from(fmt+"H",data,loc)[0]
            entries=[struct.unpack_from(fmt+"HHII",data,loc+2+12*i) for i in range(count)]
            raw=next(value for tag,_,_,value in entries if tag==273)
            self.assertGreater(raw,loc+2+12*count+4)
            self.assertEqual(len(data)-raw,2*387*259)
            self.assertEqual(any(tag==50717 for tag,*_ in entries),mode!="denied")
            if mode!="denied":
                self.assertEqual((report["width"],report["height"]),(381,255))

    def test_reject_programmatic_only_or_swapped_cfa_sites(self):
        _, reference=fixture("rggb")
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"report.json"
            sites=[dict(site=k,**v) for k,v in reference["sites"].items()]
            candidate=dict(reference,sites=sites)
            p.write_text(json.dumps(candidate))
            verify(p,reference)
            p.write_text(json.dumps(dict(candidate,panel="programmatic")))
            with self.assertRaises(AssertionError):verify(p,reference)
            sites[1]["site"],sites[2]["site"]=sites[2]["site"],sites[1]["site"]
            p.write_text(json.dumps(candidate))
            with self.assertRaises(AssertionError):verify(p,reference)

    def test_denied_fixture_produces_reason_never_numeric_sites(self):
        _, report=fixture("denied")
        self.assertEqual(report,dict(panel="visible",state="refused",reason="declaredLevels"))
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"report.json"
            p.write_text(json.dumps(dict(report,sites=[])))
            with self.assertRaises(AssertionError):verify(p,report)


if __name__=="__main__":
    unittest.main()
