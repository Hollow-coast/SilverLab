import contextlib
import csv
import hashlib
import io
import json
import math
import os
from pathlib import Path
import tempfile
import unittest

import v042_vision500t_reference as ref


def synthetic():
    # A non-monotone toe on purpose; the known H corridor then ascends strictly.
    d = ref.Curve((0, .6, 1.5, 2.5, 4.75, 5), (.31, .30, .65, 1.16, 2.25, 2.40))
    g = ref.Curve((0, 5), (-2.0, -1.0))
    return ref.Reference({(kind,c):obj for kind,obj in (("density", d), ("grain", g))
                          for c in "RGB"}, {})


class GateTest(unittest.TestCase):
    def test_log_plot_is_interpolated_before_sigma_scale_conversion(self):
        value = synthetic().evaluate("G",h=2.5)
        self.assertAlmostEqual(value["D_absolute"],1.16,places=13)
        self.assertAlmostEqual(value["sigma_D"],math.sqrt(.01*.1),places=13)
        self.assertAlmostEqual(value["rms_1000sigma_D"]/1000,value["sigma_D"],places=13)
        self.assertNotAlmostEqual(value["sigma_D"],(.01+.1)/2,places=4)
        self.assertLess(value["sigma_D_read_range"][0],value["sigma_D"])
        self.assertGreater(value["sigma_D_read_range"][1],value["sigma_D"])

    def test_inverse_refuses_to_pick_a_root_in_the_toe(self):
        study=synthetic()
        self.assertAlmostEqual(study.evaluate("R",h=.6)["D_absolute"],.30)
        with self.assertRaisesRegex(ref.ReferenceError,"outside shared monotone"):
            study.evaluate("R",density=.30)
        solved=study.evaluate("R",density=1.16)
        self.assertAlmostEqual(solved["log_relative_exposure_plot"],2.5,places=13)
        self.assertLess(solved["H_read_range"][0],2.5)
        self.assertGreater(solved["H_read_range"][1],2.5)
        with self.assertRaises(ref.ReferenceError):
            study.evaluate("R",density=.65)
        with self.assertRaises(ref.ReferenceError):
            study.evaluate("R",density=2.25)

    def test_inverse_rejects_reversals_and_invalid_knots(self):
        cases=[
            ((),()),
            ((0,1.,1.,5),(.1,.2,.3,.4)),
            ((0,math.nan,5),(.1,.2,.3)),
            ((0,1,5),(.1,math.inf,.3)),
        ]
        for xs,ys in cases:
            with self.subTest(xs=xs,ys=ys),self.assertRaises(ref.ReferenceError):
                ref.Curve(xs,ys)
        for ys in ((.1,.2,.2,.35),(.1,.3,.2,.35)):
            d=ref.Curve((0,1.5,2.5,5),ys)
            with self.assertRaisesRegex(ref.ReferenceError,"not strictly monotone"):
                d.invert(.24)

    def test_invalid_queries_refuse_and_valid_forward_endpoints_stay_in_bounds(self):
        study=synthetic()
        for h in (-.001,5.001,math.inf,-math.inf,math.nan):
            with self.subTest(h=h),self.assertRaises(ref.ReferenceError):
                study.evaluate("B",h=h)
        for code in ("X","RG",""):
            with self.subTest(code=code),self.assertRaises(ref.ReferenceError):
                study.evaluate(code,h=1.)
        with self.assertRaises(ref.ReferenceError):
            study.evaluate("B",h=1.,density=2.)
        with self.assertRaises(ref.ReferenceError):
            study.evaluate("B")
        for h in (0.,5.):
            a=study.evaluate("B",h=h)
            self.assertTrue(a["H_read_range_clipped_to_chart"])
            self.assertTrue(all(0<=x<=5 for x in a["H_read_range"]))

    def test_extrema_include_an_interior_curve_vertex(self):
        p=ref.Curve((0,2.49,2.50,2.51,5),(-3,-3,-1,-3,-3))
        self.assertEqual(p.extrema(2.48,2.52),(-3.,-1.))
        with self.assertRaisesRegex(ref.ReferenceError,"invalid interpolation bracket"):
            p.extrema(3.,2.)

    def test_source_guard_precedes_parser_for_wrong_size_and_wrong_hash(self):
        with tempfile.TemporaryDirectory() as loc:
            p=Path(loc)/"untrusted.pdf"
            for blob in (b"%PDF-1.4\n",bytes(ref.OLD["bytes"])):
                p.write_bytes(blob)
                with self.assertRaisesRegex(ref.ReferenceError,"does not match pinned"):
                    ref.extract(p)
            link=Path(loc)/"symlink.pdf"
            link.symlink_to(p)
            with self.assertRaisesRegex(ref.ReferenceError,"regular"):
                ref.extract(link)


OLD_PATH=os.environ.get("D1_PDF_2015")
NEW_PATH=os.environ.get("D1_PDF_2026")
TABLE_SHA="2b71aff6700d7b74946fad767c3e61ac0506e38c7b3c363f66d43a6c0099d1bc"


@unittest.skipUnless(OLD_PATH,"provide official pinned PDF via D1_PDF_2015 to exercise real curve")
class OfficialClassicTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.reference=ref.extract(OLD_PATH)

    def test_axis_families_labels_and_conditioning(self):
        a=self.reference.provenance["axes"]
        self.assertEqual(a["sigma_ticks"],15)
        self.assertEqual(a["sigma_labeled_ticks"],12)
        self.assertLess(max(a["max_tick_residual_pt"].values()),.04)
        self.assertAlmostEqual(a["y_pt_per_decade"],-57.8280,places=3)
        labels=self.reference.provenance["curves"]
        self.assertEqual(set(labels),{t+"_"+c for t in ("density","grain") for c in "RGB"})
        self.assertEqual(labels["grain_G"]["stroke_seq"],labels["grain_R"]["stroke_seq"])
        self.assertNotEqual(labels["grain_G"]["subpath"],labels["grain_R"]["subpath"])
        for c in "RGB":
            self.assertGreater(self.reference.provenance["lookups"]["minimum_density_slope_D_per_chart_H"][c],.20)

    def test_roundtrip_inside_and_refuse_each_channels_toe_and_nonfinite(self):
        for c in "RGB":
            for h in (1.7,1.9,2.2,2.5,3.0,3.4,4.0,4.5):
                forward=self.reference.evaluate(c,h=h)
                inverse=self.reference.evaluate(c,density=forward["D_absolute"])
                self.assertAlmostEqual(inverse["log_relative_exposure_plot"],h,places=11)
                self.assertAlmostEqual(inverse["sigma_D"],forward["sigma_D"],places=13)
            for x in (self.reference.evaluate(c,h=.3)["D_absolute"],math.nan,math.inf,100,-1):
                with self.assertRaises(ref.ReferenceError):
                    self.reference.evaluate(c,density=x)

    def test_private_export_is_exact_and_refuses_existing_destination(self):
        with tempfile.TemporaryDirectory() as place:
            p=Path(place)/"new-data"
            details=ref.export(self.reference,p)
            table=p/details["table"]["path"]
            data=table.read_bytes()
            self.assertEqual(hashlib.sha256(data).hexdigest(),TABLE_SHA)
            self.assertEqual(details["table"]["sha256"],TABLE_SHA)
            rows=list(csv.DictReader(io.StringIO(data.decode("utf-8"))))
            self.assertEqual(len(rows),153)
            self.assertEqual(len({(r["channel"],r["log_relative_exposure_plot"]) for r in rows}),153)
            self.assertEqual({r["source_sha256"] for r in rows},{ref.OLD["sha256"]})
            self.assertEqual(json.loads((p/"provenance.json").read_text())["source"],ref.OLD)
            with self.assertRaises(FileExistsError): ref.export(self.reference,p)
            self.assertEqual(table.read_bytes(),data)

    def test_mutated_same_length_pdf_refuses(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/"mutated.pdf"
            raw=bytearray(Path(OLD_PATH).read_bytes())
            raw[-1]^=1
            p.write_bytes(raw)
            with self.assertRaisesRegex(ref.ReferenceError,"does not match pinned"):
                ref.extract(p)


@unittest.skipUnless(NEW_PATH,"provide official pinned PDF via D1_PDF_2026 for revised-only audit")
class OfficialRevisionTest(unittest.TestCase):
    def test_raster_is_audited_separately_and_cannot_enter_lookup(self):
        doc=ref.audit_new(NEW_PATH)
        self.assertEqual(doc["source"],ref.NEW)
        self.assertEqual(doc["pixel_size"],[587,574])
        self.assertFalse(doc["numeric_lookup_used"])
        self.assertTrue(doc["revised_undercoat_notice"])
        with self.assertRaisesRegex(ref.ReferenceError,"does not match pinned"):
            ref.extract(NEW_PATH)
        if OLD_PATH:
            with self.assertRaisesRegex(ref.ReferenceError,"does not match pinned"):
                ref.audit_new(OLD_PATH)

    def test_bad_revision_does_not_emit_a_numeric_cli_reply(self):
        out,errors=io.StringIO(),io.StringIO()
        import sys
        from unittest.mock import patch
        with patch.object(sys,"argv",["vision500t_reference.py","--pdf",NEW_PATH,
                                      "lookup","--channel","G","--logh","2.5"]), \
                contextlib.redirect_stdout(out),contextlib.redirect_stderr(errors):
            code=ref.main()
        self.assertEqual(code,2)
        self.assertEqual(out.getvalue(),"")
        self.assertIn("D1 REFUSED:",errors.getvalue())


if __name__=="__main__":
    unittest.main()
