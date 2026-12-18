"""Signal/repeat and validation tests of the actual public C05 CLI path."""
from array import array
import json
from pathlib import Path
import shutil
import tempfile
import unittest

from ptc import analyse, manifest, read_all
from ptc_dng import NativeDng, RawError
from ptc_fixture import dng, generate, W, H


class PairedPtcTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp=tempfile.TemporaryDirectory(prefix="ptc-test-")
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.root=Path(cls.tmp.name)
        generate(cls.root)

    def run_manifest(self,path):
        spec=manifest(path)
        return analyse(spec,*read_all(path,spec))

    def altered(self,edit):
        directory=self.root/"iso100"
        spec=json.loads((directory/"manifest.json").read_text())
        edit(spec)
        path=directory/"negative.json"
        path.write_text(json.dumps(spec))
        return self.run_manifest(path)

    def replace_input(self,fixture,expect,kind="train",member=0):
        path=self.root/"iso100"/"replacement.dng"
        shutil.copyfile(self.root/"metadata"/(fixture+".dng"),path)
        def edit(x):
            next(p for p in x["pairs"] if p["kind"]==kind)["files"][member]=path.name
        with self.assertRaisesRegex(RawError,expect):
            self.altered(edit)

    def test_shadow_even_with_matching_pair_means(self):
        path=self.root/"iso100"/"manifest.json"
        spec=manifest(path)
        model,groups,pairs=read_all(path,spec)
        row=next(p for p in pairs if p["kind"]=="train")
        row["sites"]["R"]["quadrant_span_dn"]=1000.
        with self.assertRaisesRegex(RawError,"quadrant span"):
            analyse(spec,model,groups,pairs)

    def test_two_iso_recover_native_site_noise_without_promoting_synthetic(self):
        for iso in (100,400):
            with self.subTest(iso=iso):
                directory=self.root/f"iso{iso}"
                result=self.run_manifest(directory/"manifest.json")
                truth=json.loads((directory/"truth.json").read_text())["sites"]
                self.assertEqual("synthetic",result["dataset_kind"])
                self.assertEqual("engineering_fit_not_hardware_certification",result["outcome"])
                self.assertEqual(set(truth),set(result["sites"]))
                for site,model in result["sites"].items():
                    k=model["slope_k_dn2_per_dn"]; o=model["intercept_temporal_dn2"]; w=model["usable_dn"]
                    self.assertLess(abs(k/truth[site]["K"]-1),.05)
                    self.assertLess(abs(o/truth[site]["O_including_quantization"]-1),.10)
                    self.assertLess(model["holdout_max_relative_error"],.10)
                    self.assertAlmostEqual(k/w,model["normalized_s"])
                    self.assertAlmostEqual(o/w**2,model["normalized_o"])
                    self.assertIsNotNone(model["conditional_repeat_ci"])
                    self.assertIsNone(model["electrons"])
                    self.assertLess(model["matched_dark_variance_median_dn2"],45)
                self.assertNotIn(".dng", json.dumps(result))

    def test_refuse_non_native_invalid_and_bad_conditions(self):
        for fixture,expect in (
                ("residual","noise reduction"),("malformed-rational","rational denominator"),
                ("linearraw","exactly one CFA"),("burst","processed/multi-frame"),("bad-strip","offset out of bounds"),
                ("odd-area","odd Bayer ActiveArea"),("shutter-conflict","conflict"),
                ("clipped","clipped"),("wrong-iso","ISO")):
            with self.subTest(fixture=fixture): self.replace_input(fixture,expect)
        with self.assertRaisesRegex(RawError,"mixed ISO/gain"):
            self.altered(lambda m:m["pairs"][0].update(gain_token="wrong_gain"))
        def attest(m): m.update(dataset_kind="native",capture="single-linear-bayer-native")
        with self.assertRaisesRegex(RawError,"synthetic|fixture|QA"):
            self.altered(attest)

    def test_duplicate_pixels_even_with_distinct_header(self):
        directory=self.root/"iso100"
        original=directory/"dark-0-0-A.dng"
        duplicate=directory/"different-file-and-header.dng"
        duplicate.write_bytes(original.read_bytes()+b"separate synthetic note")
        with self.assertRaisesRegex(RawError,"duplicate CFA payload"):
            self.altered(lambda m:m["pairs"][0]["files"].__setitem__(1,duplicate.name))

    def test_insufficient_heldout_levels(self):
        def no_hold(m):
            for p in m["pairs"]:
                if p["kind"]=="holdout":p.update(kind="train",level="fake-"+p["level"])
        with self.assertRaisesRegex(RawError,"independent holdout"):
            self.altered(no_hold)

    def test_insufficient_dynamic_range(self):
        # Keep the physical noise of independent fixtures but shrink their global
        # signals; all pair/mode/shutter checks pass before span rejection.
        directory=self.root/"iso100"
        def narrow(m):
            for i,p in enumerate(m["pairs"]):
                if p["kind"]=="dark": continue
                level=int(p["level"].rsplit("-",1)[1])
                for k,n in enumerate(p["files"]):
                    path=directory/f"narrow-{i}-{k}.dng"
                    with NativeDng(directory/n) as frame:
                        pixels=array("H",(value-int(.80*level)
                                           for y in range(H) for value in frame.row(y,0,W)))
                    path.write_bytes(dng(pixels,100))
                    p["files"][k]=path.name
        with self.assertRaisesRegex(RawError,"insufficient native dynamic range"):
            self.altered(narrow)


if __name__=="__main__":
    unittest.main()
