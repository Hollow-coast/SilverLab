"""Engineering Callier validations on independent roles/placements and known density."""
from contextlib import redirect_stderr, redirect_stdout
import csv
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest

from callier import analyze, FIELDS, GEOMETRIES, Rejected, main
from callier_fixture import LEVELS, expected, manifest, roi_rows


def csv_bytes(rows):
    f = io.StringIO(newline="")
    c = csv.writer(f)
    c.writerow(FIELDS)
    c.writerows(rows)
    return f.getvalue().encode()


def replay(m=None, r=None):
    m = manifest() if m is None else m
    r = roi_rows(m) if r is None else r
    return analyze(json.dumps(m).encode(), csv_bytes(r))


def slot(name):
    return FIELDS.index(name)


def changed_signal(row, center):
    for k,v in (("mean_dn",center),("sd_dn",1.),("max_dn",center+2.),("min_dn",center-2.)):
        row[slot(k)] = str(v)


def replace_density(rows, geom, patch, d):
    for repeat in ("r1","r2","r3"):
        group = {r[3]:r for r in rows if (r[0],r[1],r[2])==(geom,repeat,patch)}
        dark, opn = (float(group[x][slot("mean_dn")]) for x in ("dark","open"))
        changed_signal(group["sample"],dark+(opn-dark)*10**(-d))


class CallierTest(unittest.TestCase):
    def test_known_density_manifests_and_true_holdout_recovery(self):
        m = manifest()
        raw = csv_bytes(roi_rows(m))
        man = json.dumps(m).encode()
        out = analyze(man,raw)
        self.assertEqual(out["input_sha256"],{"manifest":hashlib.sha256(man).hexdigest(),
                                              "roi_csv":hashlib.sha256(raw).hexdigest()})
        self.assertEqual(out["provenance"],"synthetic")
        self.assertEqual(out["status"],"observations")
        self.assertIsNone(out["traceable_uncertainty"])
        for p in out["patches"]:
            step=next(x for name,role,x in LEVELS if name==p["id"])
            for g in GEOMETRIES:
                self.assertAlmostEqual(p["d_total"][g]["mean"],expected(g,step),delta=.0008)
                self.assertGreater(p["d_total"][g]["repeat_sd"],0)
                if step:
                    self.assertAlmostEqual(p["d_net"][g]["mean"],expected(g,step)-expected(g,0),delta=.0012)
                    self.assertNotAlmostEqual(p["q_total"]["value"],p["q_net"]["value"],places=3)
            self.assertEqual(len(p["repeats"]),3)
        hold=out["holdout"]
        self.assertEqual(hold["status"],"compared")
        self.assertTrue(hold["passes_engineering_target"])
        self.assertLess(hold["max_abs_error_d"],.008)
        self.assertLess(hold["rmse_d"],hold["identity_rmse_d"])

    def test_without_fog_no_invented_zero(self):
        m=manifest()
        m["patches"]=[p for p in m["patches"] if p["id"]!="base"]
        res=replay(m,[r for r in roi_rows(m) if r[2]!="base"])
        self.assertIsNone(res["base_fog_patch"])
        for p in res["patches"]:
            self.assertIsNotNone(p["q_total"]["value"])
            self.assertIsNone(p["d_net"])
            self.assertEqual(p["q_net"],{"value":None,"status":"base_fog_not_measured"})

    def test_invalid_luminance_and_zero_quotient_stay_diagnostic(self):
        m=manifest()
        for case in ("open=dark","floor","above_one","zero","near_zero"):
            rows=roi_rows(m)
            match={r[3]:r for r in rows if (r[0],r[1],r[2])==("diffuse","r1","s01")}
            dark,opn=(float(match[k][slot("mean_dn")]) for k in ("dark","open"))
            if case=="open=dark":
                changed_signal(match["open"],dark)
            elif case=="floor":
                changed_signal(match["sample"],dark+1)
            elif case=="above_one":
                changed_signal(match["sample"],opn+1)
            else:
                replace_density(rows,"diffuse","s01",0 if case=="zero" else .004)
            r=replay(m,rows)
            p=next(p for p in r["patches"] if p["id"]=="s01")
            self.assertIsNone(p["q_total"]["value"])
            self.assertNotEqual(r["holdout"]["status"],"compared")
            reason = p["repeats"][0]["diffuse"]["status"]
            exp = {"open=dark":"nonpositive_open_minus_dark","floor":"sample_below_floor",
                   "above_one":"transmission_above_one","zero":"ok","near_zero":"ok"}[case]
            if case=="zero":
                # Floating point synthesis at T=1 preserves exact open DN.
                self.assertEqual(p["d_total"]["diffuse"]["mean"],0.)
            self.assertEqual(reason,exp)

    def test_below_one_is_anomalous_not_capped(self):
        rows=roi_rows(manifest())
        replace_density(rows,"directed","s03",.53)
        r=replay(r=rows)
        p=next(p for p in r["patches"] if p["id"]=="s03")
        self.assertLess(p["q_total"]["value"],1.)
        self.assertIn("below_one",p["q_total"]["status"])
        self.assertTrue(r["anomaly_below_one"])
        self.assertEqual(r["status"],"diagnostic_only")
        self.assertNotEqual(r["holdout"]["status"],"compared")

    def test_holdout_outside_supported_density_not_extrapolated(self):
        rows=roi_rows(manifest())
        replace_density(rows,"diffuse","s05",.145)
        r=replay(r=rows)
        h=r["holdout"]
        self.assertEqual(h["status"],"unavailable")
        row=next(p for p in h["rows"] if p["patch"]=="s05")
        self.assertEqual(row["status"],"outside_observed_support")
        self.assertIsNone(row["predicted_directed_d"])

    def test_manifest_gates_quality_and_source(self):
        cases=(
            (lambda m:m["detector"].update(auto_levels=True),"linear DN"),
            (lambda m:m["detector"].update(gamma=2.2),"linear DN"),
            (lambda m:m["detector"]["linearity"].update(verified=False),"unconfirmed"),
            (lambda m:m["detector"]["linearity"].update(valid_dn=[200,60000]),"outside verified"),
            (lambda m:m["detector"]["linearity"].update(valid_dn=None),"measured linear DN"),
            (lambda m:m["geometries"]["directed"].update(spectrum_id="other-spectrum"),"spectrum"),
            (lambda m:m["geometries"]["directed"].update(temperature_c=34),"temperatures"),
            (lambda m:m["geometries"]["directed"].update(registration_verified=False),"registration"),
            (lambda m:m["sample"].update(same_strip_attested=False),"same processed strip"),
            (lambda m:m.update(provenance="measurement_supplied"),"test-identified"),
        )
        for fn,err in cases:
            with self.subTest(err=err):
                m=manifest()
                rows=roi_rows(m)
                fn(m)
                with self.assertRaisesRegex(Rejected,err):
                    replay(m,rows)

    def test_reject_bad_csv_group_frames_linearity_and_range(self):
        def wrong_frame(rows):
            later = next(x for x in rows if x[1]=="r2")
            later[slot("frame_id")] = rows[0][slot("frame_id")]
        def duplicate_payload(rows):
            a = "f"*64
            rows[0][slot("frame_sha256")] = a
            rows[1][slot("frame_sha256")] = a
        def set1(field,value):
            return lambda rows:rows[0].__setitem__(slot(field),value)
        cases=(
            (lambda r:r.pop(), "missing dark/open/sample"),
            (lambda r:r.append(r[0].copy()), "duplicate geometry"),
            (wrong_frame,"frame ID reused"),
            (duplicate_payload,"duplicate frame payload"),
            (set1("exposure_s",.15),"unmatched acquisition conditions"),
            (set1("config_id","unverified"),"unmatched acquisition conditions"),
            (set1("temperature_c",25),"unmatched acquisition conditions"),
            (set1("x",1),"ROI pixels must match"),
            (set1("clipped_pixels",1),"clipped"),
            (set1("max_dn",65535),"clipped"),
            (set1("mean_dn","NaN"),"finite"),
        )
        for fn,err in cases:
            with self.subTest(err=err):
                rows=roi_rows(manifest())
                fn(rows)
                with self.assertRaisesRegex(Rejected,err):
                    replay(r=rows)

    def test_cli_uses_fresh_output_and_writes_summary(self):
        with tempfile.TemporaryDirectory() as v:
            p=Path(v)
            m=p/"manifest.json"
            c=p/"roi.csv"
            m.write_text(json.dumps(manifest()))
            c.write_bytes(csv_bytes(roi_rows(manifest())))
            out=p/"result.json"
            summary=p/"summary.csv"
            args=[str(m),str(c),"--out",str(out),"--csv",str(summary)]
            with redirect_stdout(io.StringIO()):
                self.assertEqual(main(args),0)
            self.assertEqual(json.loads(out.read_text())["schema"],"silverlab.callier-result/1")
            with summary.open() as f:
                self.assertEqual(len(list(csv.DictReader(f))),8)
            before=out.read_bytes()
            with redirect_stderr(io.StringIO()):
                self.assertEqual(main(args),2)
            self.assertEqual(before,out.read_bytes())


if __name__=="__main__":
    unittest.main()
