"""Known native CFA band responses, no extrapolation, and optical/unit guard tests."""
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest

from cfa_response import analyze, main, Reject, SITES
from cfa_response_fixture import synthetic


def replay(x):
    return analyze(json.dumps(x).encode())


def relabel(x,suffix):
    b=deepcopy(x)
    b["id"]+=suffix
    for f in b["frames"]:
        f["id"]+=suffix
        f["sha256"]=hashlib.sha256(f["id"].encode()).hexdigest()
    return b


class ResponseTest(unittest.TestCase):
    def test_band_truth_relative_weight_and_no_false_electrons(self):
        m,t=synthetic()
        r=replay(m)
        self.assertEqual(len(r["reports"]),33)
        self.assertEqual(r["provenance"],"synthetic")
        self.assertIsNone(r["electrons_per_photon"])
        self.assertIsNone(r["absolute_qe"])
        self.assertIsNone(r["traceable_uncertainty"])
        scale=r["one_common_weight_divisor"]
        for b in r["reports"]:
            truth=t["bands"][b["id"]]
            self.assertAlmostEqual(b["dose"],truth["dose"],places=9)
            self.assertTrue(2<b["photon_equivalent_width_nm"]<10)
            for site in SITES:
                x=b["sites"][site]
                value=x["dn_per_relative_photon_dose"]
                self.assertAlmostEqual(value,truth["expected_dn_per_dose"][site],places=10)
                self.assertAlmostEqual(value/scale,x["one_common_weight"],places=14)
                self.assertGreater(x["response_repeat_sd"],0)
        # A common divisor must not erase the unequal green-channel amplitudes.
        p=next(b for b in r["reports"] if b["id"]=="b540")["sites"]
        self.assertNotEqual(p["G1"]["one_common_weight"],p["G2"]["one_common_weight"])
        check=r["heldout_band_prediction"]
        self.assertEqual(check["evaluated_cases"],16)
        self.assertTrue(check["passes_engineering_target"])
        self.assertLess(check["max_absolute_relative_error"],.01)

    def test_energy_photon_rate_and_dose_equivalence(self):
        a=replay(synthetic()[0])
        b=replay(synthetic(True)[0])
        for x,y in zip(a["reports"],b["reports"]):
            self.assertAlmostEqual(x["dose"],y["dose"],places=9)
            self.assertAlmostEqual(x["center_nm"],y["center_nm"],places=10)
            for s in SITES:
                a_,b_=(r["sites"][s]["dn_per_relative_photon_dose"] for r in (x,y))
                self.assertAlmostEqual(a_,b_,places=13)

    def test_extra_prescribed_outside_support_is_partial_even_if_16_valid(self):
        s,_=synthetic()
        band=relabel(next(b for b in s["bands"] if b["id"]=="h625"),"-outside")
        band["wavelength_nm"]=[v+85 for v in band["wavelength_nm"]]
        band["usable_support_nm"]=[v+85 for v in band["usable_support_nm"]]
        band["components_nm"]=[[v+85 for v in p] for p in band["components_nm"]]
        s["bands"].append(band)
        r=replay(s)["heldout_band_prediction"]
        self.assertEqual(r["status"],"partial_informative_support")
        self.assertEqual(r["evaluated_cases"],16)
        self.assertEqual(r["unevaluated_informative_cases"],4)
        self.assertFalse(r["enough_for_full_target"])
        self.assertFalse(r["passes_engineering_target"])
        for row in r["rows"]:
            if row["band_id"]==band["id"]:
                self.assertEqual(row["status"],"outside_observed_training_support")
                self.assertIsNone(row["predicted_dn_per_relative_photon_dose"])

    def test_large_train_gap_does_not_interpolate_and_below_floor_is_not_zero(self):
        s,_=synthetic()
        s["bands"]=[b for b in s["bands"] if b["id"] not in ("b520","b530","b540")]
        r=replay(s)["heldout_band_prediction"]
        self.assertFalse(r["passes_engineering_target"])
        self.assertIn("unsupported_training_band_gap",[a["status"] for a in r["rows"]])
        s,_=synthetic()
        b=next(b for b in s["bands"] if b["id"]=="h535")
        match=next(d for d in s["dark_sets"] if d["id"]==b["dark_set_id"])
        for f,g in zip(b["frames"],match["frames"]):
            f["sites"]["R"].update(g["sites"]["R"])
        report=replay(s)
        case=next(b for b in report["reports"] if b["id"]=="h535")["sites"]["R"]
        self.assertIsNone(case["dn_per_relative_photon_dose"])
        held=report["heldout_band_prediction"]
        self.assertEqual(held["noninformative_below_floor_cases"],1)
        self.assertFalse(held["passes_engineering_target"])

    def test_ascii_group_scale_and_native_provenance(self):
        changes=(
            (lambda s:s["reference"].update(common_across_bands=False),"reference scale"),
            (lambda s:s["reference"].update(same_optical_plane=False),"reference scale"),
            (lambda s:s["reference"].pop("monitor_id"),"monitor"),
            (lambda s:s["capture"].update(linear=False),"verified linear"),
            (lambda s:s["capture"].update(processing="RAW+"),"native Bayer"),
            (lambda s:s.update(provenance="measurement_supplied"),"synthetic fixture"),
            (lambda s:s["bands"][0].update(scale_id="separate-peak-scaled"),"incompatible"),
            (lambda s:s["bands"][0].update(unit="lux"),"unit"),
            (lambda s:s["bands"][0].update(dark_set_id="never-captured"),"missing dark"),
            (lambda s:s["bands"][0].update(exposure_s=.02),"matching exposure"),
            (lambda s:s["bands"][0]["frames"][0].update(mode="stack"),"unmatched module"),
            (lambda s:s["bands"][0]["frames"][0].update(gain_id="automatic"),"unmatched module"),
            (lambda s:s["bands"][0]["frames"][0].update(exposure_s=.02),"exposure"),
            (lambda s:s["bands"][0]["frames"][0].update(roi=[34,32,128,128]),"ROI moved"),
            (lambda s:s["bands"][0]["frames"][0]["sites"]["R"].update(clipped=1),"clipping"),
            (lambda s:s["bands"][0]["frames"][0].update(sha256=s["dark_sets"][0]["frames"][0]["sha256"]),"reused"),
        )
        for change,error in changes:
            with self.subTest(error=error):
                s,_=synthetic()
                change(s)
                with self.assertRaisesRegex(Reject,error):replay(s)

    def test_sampled_leakage_and_no_silent_support_trimming(self):
        s,_=synthetic()
        first=s["bands"][0]
        first["usable_support_nm"]=[398,423]
        first["values"][first["wavelength_nm"].index(418)] = .9*max(first["values"])
        with self.assertRaisesRegex(Reject,"leakage"):replay(s)
        s,_=synthetic()
        b=s["bands"][0]
        b["declared_leak_fraction"]=.01
        with self.assertRaisesRegex(Reject,"leakage"):replay(s)
        s,_=synthetic()
        b=s["bands"][0]
        b["values"][b["wavelength_nm"].index(405)] = 1e-3
        with self.assertRaisesRegex(Reject,"nonzero spectral segments"):replay(s)
        s,_=synthetic()
        s["bands"][0]["values"][0] = float("nan")
        with self.assertRaisesRegex(Reject,"finite"):replay(s)
        s,_=synthetic()
        b=s["bands"][-1]
        b["components_nm"]=b["components_nm"][:1]
        with self.assertRaisesRegex(Reject,"mixture"):replay(s)

    def test_cli_output_paths_and_manifest_identity(self):
        with tempfile.TemporaryDirectory() as t:
            d=Path(t)
            p=d/"manifest.json"
            out=d/"result.json"
            csv=d/"bands.csv"
            p.write_text(json.dumps(synthetic()[0]))
            args=[str(p),"--out",str(out),"--csv",str(csv)]
            with redirect_stdout(io.StringIO()):self.assertEqual(main(args),0)
            r=json.loads(out.read_text())
            self.assertEqual(r["manifest_sha256"],hashlib.sha256(p.read_bytes()).hexdigest())
            self.assertNotIn(t,out.read_text())
            self.assertEqual(len(csv.read_text().splitlines()),133)
            with redirect_stderr(io.StringIO()):self.assertEqual(main(args),2)

    def test_ci_policy_isolated_static_context_cases(self):
        path=Path(__file__).resolve().parents[2]/".github/workflows/ci.yml"
        if not path.is_file():
            self.skipTest("GitHub workflow is intentionally not packaged in the standalone kit")
        y=path.read_text()
        begin=y.index("\nconcurrency:\n")
        end=y.index("\npermissions:",begin)
        block=y[begin:end]
        parts=("github.event_name == 'pull_request' && format('{0}-pr-{1}', github.workflow, github.ref)",
               "github.event_name == 'push' && format('{0}-main-{1}', github.workflow, github.sha)",
               "|| format('{0}-manual-{1}', github.workflow, github.run_id)",
               "cancel-in-progress: ${{ github.event_name == 'pull_request' }}")
        self.assertTrue(all(part in block for part in parts))
        # Truth table for the exact expression above, not an Actions-runtime
        # claim. Old reruns retain the old YAML/ref group and differ by prefix.
        def model(event,sha,ref,id_):
            kind,key=("pr",ref) if event=="pull_request" else ("main",sha) if event=="push" else ("manual",id_)
            return ("CI-"+kind+"-"+key,event=="pull_request")
        main_ref="refs/heads/main"
        first=model("push","aaa",main_ref,"1")
        second=model("push","bbb",main_ref,"2")
        self.assertNotEqual(first[0],second[0])
        self.assertFalse(first[1] or second[1])
        self.assertNotEqual(first[0],model("workflow_dispatch","aaa",main_ref,"3")[0])
        pr="refs/pull/5/merge"
        self.assertEqual(model("pull_request","aaa",pr,"9"),model("pull_request","bbb",pr,"10"))
        self.assertTrue(model("pull_request","aaa",pr,"9")[1])
        self.assertNotEqual(first[0],"ci-"+main_ref)


if __name__=="__main__":
    unittest.main()
