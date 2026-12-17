"""Known presampled analytic SFR, robust quality gates, and PGM/scale handling."""
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest

from slanted_edge import analyze, Invalid, main, pgm
from slanted_edge_fixture import config, edge, generate, mtf


class SlantedEdgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp=tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.root=Path(cls.temp.name)
        generate(cls.root)
        cls.man=json.loads((cls.root/"manifest.json").read_text())
        cls.truth=json.loads((cls.root/"truth.json").read_text())["records"]

    def trial(self, s=None):
        return analyze(json.dumps(self.man if s is None else s).encode(),self.root)

    def one(self,name,orientation="near_vertical"):
        s=config()
        s["records"]=[{"id":name,"group":"test","repeat":"r1","file":name+".pgm",
                      "field_id":"center","orientation":orientation,"roi_origin_px":[2,4]}]
        return s

    def test_analytic_directional_pixel_integrated_sfr_and_missing_mtf10(self):
        r=self.trial()
        self.assertEqual(r["status"],"completed")
        self.assertEqual(r["scope"],"end_to_end_system_sfr_not_lens_mtf")
        self.assertIsNone(r["known_lens_mtf"])
        self.assertIsNone(r["known_scanner_only_mtf"])
        for row in r["records"]:
            known=self.truth[row["id"]]
            f50=row["mtf50"]["cycles_per_pixel"]
            f10=row["mtf10"]["cycles_per_pixel"]
            self.assertLess(abs(f50/known["mtf50_true"]-1),.04)
            if known["mtf10_true"] is None:
                self.assertIsNone(f10)
                self.assertEqual(row["mtf10"]["reason"],"not_reached_in_usable_band")
            else:
                self.assertLess(abs(f10/known["mtf10_true"]-1),.04)
            n=row["edge_fit"]["normal_xy_dark_to_bright"]
            if row["orientation"]=="near_vertical":
                self.assertGreater(abs(n[0]),.98)
            else:
                self.assertGreater(abs(n[1]),.98)
            self.assertEqual(row["curve"][0],(0.,1.))
            self.assertEqual(row["curve"][-1][0],.5)
            self.assertIsNone(row["mtf50"]["cycles_per_image_mm"])
            error=max(abs(y-mtf(f,known["normal_angle_deg"],known["sigma_x"],known["sigma_y"]))
                      for f,y in row["curve"] if .05<=f<=.4)
            self.assertLess(error,.025)
        v=r["repeatability"]["center-v"]
        h=r["repeatability"]["center-h"]
        self.assertLess(v["mtf50_max_minus_min_over_mean"],.03)
        self.assertLess(h["mtf50_max_minus_min_over_mean"],.03)
        self.assertEqual(r["repeatability"]["sharp-v"]["state"],"not_enough_eligible_repeats")
        self.assertIsNone(r["repeatability"]["sharp-v"]["mtf50_sample_sd_cycles_per_pixel"])

    def test_pixels_image_and_object_scale_are_not_mixed_or_doubled(self):
        s=deepcopy(self.man)
        s["records"]=s["records"][:1]
        sampling=s["sampling"]
        sampling.update(image_sample_pitch_um=5,image_pitch_evidence_id="fixture-sensor-grid",
                        projection_magnification=.5,magnification_evidence_id="fixture-scale")
        x=self.trial(s)
        meta=x["sampling"]
        self.assertEqual(meta["object_sample_pitch_um"],10.)
        self.assertTrue(meta["object_pitch_derived_from_image_and_magnification"])
        m=x["records"][0]["mtf50"]
        self.assertAlmostEqual(m["cycles_per_image_mm"],m["cycles_per_pixel"]*200)
        self.assertAlmostEqual(m["cycles_per_object_mm"],m["cycles_per_pixel"]*100)
        sampling.update(object_sample_pitch_um=10.,object_pitch_evidence_id="fixture-stage-grid")
        y=self.trial(s)
        self.assertFalse(y["sampling"]["object_pitch_derived_from_image_and_magnification"])
        self.assertAlmostEqual(y["records"][0]["mtf50"]["cycles_per_object_mm"],m["cycles_per_object_mm"])
        sampling["object_sample_pitch_um"]=310.
        with self.assertRaisesRegex(Invalid,"disagree"):
            self.trial(s)

    def test_true_pgmbinary_header_separator_and_first_lf_byte(self):
        b=struct.pack(">H",0x0a77)*(64*64)
        for sep in (b" ",b"\n",b"\r",b"\r\n"):
            with self.subTest(sep=sep):
                rows,maximum,sha=pgm(b"P5\n# note\n64 64\n65535"+sep+b)
                self.assertEqual((len(rows),len(rows[0]),maximum),(64,64,65535))
                self.assertAlmostEqual(rows[0][0],0x0a77/65535)
                self.assertEqual(len(sha),64)

    def test_same_pixel_payload_duplicate_even_if_comments_or_maxval_changed(self):
        original=(self.root/"center-v-r1.pgm").read_bytes()
        for hdr in (b"Comment from another importer",b"Lower numeric maxval"):
            r=deepcopy(self.man)
            r["records"]=r["records"][:1]
            other="duplicate"
            changed=original.replace(b"SilverLab synthetic 16-bit edge",hdr,1)
            if hdr.startswith(b"Lower"):
                changed=changed.replace(b"65535\n",b"60000\n",1)
            (self.root/(other+".pgm")).write_bytes(changed)
            r["records"].append({**r["records"][0],"id":"dup","repeat":"dup","file":other+".pgm"})
            result=self.trial(r)
            self.assertEqual(result["records"][1]["status"],"rejected_roi")
            self.assertIn("duplicate ROI payload",result["records"][1]["reason"])
            self.assertEqual(result["repeatability"]["center-v"]["n_mtf50"],1)

    def test_reject_nonphysical_and_low_quality_edge_data(self):
        kinds=[
            ("straight",{"angle":0.},"angle"),
            ("flat",{"defect":"flat"},"contrast"),
            ("clip",{"defect":"clip"},"clipped"),
            ("two-edges",{"defect":"double"},"edge"),
            ("halo",{"defect":"halo"},"halo|edge"),
            ("curved",{"defect":"curved"},"edge"),
            ("lighting-drift",{"defect":"drift"},"stationary"),
            ("short",{"w":56},"ROI too short")]
        for name,kwargs,message in kinds:
            with self.subTest(name=name):
                (self.root/(name+".pgm")).write_bytes(edge(**kwargs))
                r=self.trial(self.one(name))
                self.assertEqual(r["status"],"has_rejected_roi")
                self.assertRegex(r["records"][0]["reason"],message)

    def test_fail_provenance_format_and_mismatched_geometry(self):
        invalid=(
            (lambda s:s["capture"].update(gamma=2.2),"linear"),
            (lambda s:s["capture"].update(resampled=True),"linear"),
            (lambda s:s["capture"].update(sharpened=True),"linear"),
            (lambda s:s.update(provenance="measurement_supplied"),"fixture"),
            (lambda s:s["records"][0].update(file="../sample.pgm"),"relative"),
            (lambda s:s["records"][1].update(field_id="other"),"group differs"),
            (lambda s:s["sampling"].update(image_sample_pitch_um=5),"evidence|calibration"),
            (lambda s:s["sampling"].update(layout="single_cfa_site"),"stride"),
            (lambda s:s["sampling"].update(source_pixel_stride=[True,1]),"stride"),
        )
        for edit,err in invalid:
            with self.subTest(err=err):
                s=deepcopy(self.man)
                edit(s)
                with self.assertRaisesRegex(Invalid,err):
                    self.trial(s)
        s=deepcopy(self.man)
        s["records"]=s["records"][:1]
        s["records"][0]["orientation"]="near_horizontal"
        self.assertEqual(self.trial(s)["records"][0]["status"],"rejected_roi")

    def test_source_frame_is_not_a_repeat_in_same_group(self):
        s=deepcopy(self.man)
        s["records"]=s["records"][:2]
        for r in s["records"]:r["source_frame_id"]="same-original"
        with self.assertRaisesRegex(Invalid,"original frame reused"):
            self.trial(s)
        s["records"][1]["group"]="same-field-other-independent-analysis"
        self.assertEqual(self.trial(s)["status"],"completed")
        s["provenance"]="measurement_supplied"
        s["capture"]=config("measurement_supplied")["capture"]
        s["capture"]["linear"]=True
        s["records"][0].pop("source_frame_id")
        with self.assertRaisesRegex(Invalid,"original source frame"):
            self.trial(s)

    def test_cli_result_curve_and_diagnostic_exit_codes(self):
        with tempfile.TemporaryDirectory() as v:
            d=Path(v)
            source=self.root/"manifest.json"
            a=[str(source),"--out",str(d/"result.json"),"--csv",str(d/"curves.csv")]
            with redirect_stdout(io.StringIO()):
                self.assertEqual(main(a),0)
            self.assertEqual(len((d/"curves.csv").read_text().splitlines()),1+7*251)
            with redirect_stderr(io.StringIO()):
                self.assertEqual(main(a),2)
            (self.root/"bad-fixture.pgm").write_bytes(b"P6\n64 64\n65535\n")
            m=self.root/"bad-fixture.json"
            m.write_text(json.dumps(self.one("bad-fixture")))
            with redirect_stdout(io.StringIO()):
                self.assertEqual(main([str(m),"--out",str(d/"diag.json")]),3)
            self.assertEqual(json.loads((d/"diag.json").read_text())["records"][0]["status"],"rejected_roi")


if __name__=="__main__":
    unittest.main()
