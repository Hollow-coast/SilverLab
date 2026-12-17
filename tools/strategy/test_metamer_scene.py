"""Model metamer math against independent scalar trapezoids, not manufactured films."""
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import csv
import io
import json
import math
from pathlib import Path
import tempfile
import unittest

from metamer_scene import Invalid, main, search
from metamer_scene_fixture import fixture

COLORS=("r","g","b")


def run(s):
    return search(json.dumps(s).encode())


def oracle(spec,rho,layer=False):
    # Direct independent implementation with no basis or per-profile scaling.
    w=spec["wavelength_nm"]
    light=spec["illuminant"]
    other=spec["film"] if layer else spec["camera"]
    bands=other["layers" if layer else "channels"]
    exponent=(int(light["unit"]=="relative_energy_per_nm")-
              int(other["unit"]=="relative_response_per_energy"))
    result={}
    for c in COLORS:
        a=[p*q*(x/550.)**exponent for x,p,q in zip(w,light["values"],bands[c]["values"])]
        trap=lambda values:sum((v-u)*(a+b)/2 for u,v,a,b in zip(w,w[1:],values,values[1:]))
        result[c]=trap([x*y for x,y in zip(a,rho)])/trap(a)
    return result


class MetamerTest(unittest.TestCase):
    def test_actual_reported_spectra_are_bounded_and_recompute_under_both_lamps(self):
        for lamp in ("broad","led"):
            with self.subTest(lamp=lamp):
                s=fixture(lamp)
                r=run(s)
                self.assertEqual(r["status"],"witnessed_camera_metamer_pair")
                self.assertEqual(r["provenance"],"contains_synthetic")
                self.assertEqual(r["model"]["camera_basis_rank"],3)
                self.assertGreater(len(r["candidates"]),5)
                self.assertFalse(r["upper_bound_proved"])
                w=s["wavelength_nm"]
                base=oracle(s,s["anchor"]["values"])
                for item in r["candidates"]:
                    rho=item["reflectance"]
                    self.assertLessEqual(max(rho),1.)
                    self.assertGreaterEqual(min(rho),0.)
                    slope=max(abs(a-b)/(v-u) for a,b,u,v in zip(rho,rho[1:],w,w[1:]))
                    self.assertLessEqual(slope,s["anchor"]["max_abs_slope_per_nm"]+1e-13)
                    raw,h=oracle(s,rho),oracle(s,rho,True)
                    for c in COLORS:
                        self.assertAlmostEqual(raw[c],item["camera_raw_normalized"][c],places=13)
                        self.assertAlmostEqual(h[c],item["film_layer_relative_H"][c],places=13)
                        self.assertLess(abs(raw[c]-base[c]),1e-6)
                        self.assertAlmostEqual(math.log10(h[c]),item["film_layer_relative_log10H"][c],places=13)
                self.assertGreater(r["selected_pair"]["max_abs_reflectance_separation"],.1)
                self.assertLess(r["camera_pair_max_abs_delta"],1e-6)
                self.assertEqual(r["selected_pair"]["largest_span_layer"],"b")
                self.assertGreater(r["layer_ranges"]["b"]["witnessed_delta_EV"],.25)
                self.assertTrue(r["layer_ranges"]["r"]["near_row_span_in_sampled_basis"])
                self.assertTrue(r["layer_ranges"]["g"]["near_row_span_in_sampled_basis"])
                self.assertLess(r["layer_ranges"]["g"]["witnessed_lower_bound_on_H_span"],1e-12)

    def test_all_layers_in_row_span_camera_metamers_without_layer_mismatch(self):
        s=fixture(span=True)
        r=run(s)
        self.assertEqual(r["status"],"camera_metamers_no_film_mismatch_found")
        self.assertGreater(r["selected_pair"]["max_abs_reflectance_separation"],.1)
        self.assertIsNone(r["selected_pair"]["largest_span_layer"])
        self.assertTrue(all(r["layer_ranges"][c]["near_row_span_in_sampled_basis"] for c in COLORS))
        self.assertTrue(all(r["layer_ranges"][c]["witnessed_lower_bound_on_H_span"]<1e-12 for c in COLORS))

    def test_equivalent_energy_and_photon_input_representations(self):
        s=fixture("led")
        baseline=run(s)
        x=deepcopy(s)
        e=x["illuminant"]
        e["unit"]="relative_photons_per_nm"
        e["values"]=[a*w/550. for a,w in zip(e["values"],x["wavelength_nm"])]
        for kind,key in (("film","layers"),("camera","channels")):
            q=x[kind]
            q["unit"]="relative_response_per_energy"
            for v in q[key].values():
                v["values"]=[a*w/550. for a,w in zip(v["values"],x["wavelength_nm"])]
        repr_=run(x)
        self.assertEqual(repr_["model"]["camera_energy_photon_conversion_power"],-1)
        self.assertEqual(repr_["model"]["film_energy_photon_conversion_power"],-1)
        for c in COLORS:
            self.assertAlmostEqual(baseline["layer_ranges"][c]["witnessed_delta_EV"],
                                   repr_["layer_ranges"][c]["witnessed_delta_EV"],places=9)

    def test_rank_conditioning_and_zero_exposure_are_explicit_diagnostics(self):
        s=fixture()
        c=s["camera"]["channels"]
        c["g"]=deepcopy(c["r"])
        c["g"]["values"]=[a+1e-12*(1+i/len(c["r"]["values"])) for i,a in enumerate(c["r"]["values"])]
        r=run(s)
        self.assertEqual(r["status"],"diagnostic_rank_deficiency")
        self.assertEqual(r["model"]["camera_basis_rank"],2)
        self.assertIsNone(r["selected_pair"])
        s=fixture()
        s["anchor"]["values"]=[0.]*len(s["wavelength_nm"])
        r=run(s)
        self.assertEqual(r["status"],"diagnostic_uninformative_zero_exposure")
        self.assertTrue(all(r["candidates"][0]["film_layer_relative_log10H"][c] is None for c in COLORS))

    def test_boundary_anchor_without_admissible_direction_is_not_a_global_uniqueness_claim(self):
        s=fixture()
        s["anchor"]["values"]=[1.]*len(s["wavelength_nm"])
        r=run(s)
        self.assertEqual(r["status"],"diagnostic_no_feasible_example_in_sampled_directions")
        self.assertIsNone(r["selected_pair"])
        self.assertFalse(r["upper_bound_proved"])

    def test_witnessed_range_is_lower_bound_and_pair_can_be_reconstructed(self):
        r=run(fixture("led"))
        self.assertFalse(r["upper_bound_proved"])
        for c in COLORS:
            item=r["layer_ranges"][c]
            lo=min(x["film_layer_relative_H"][c] for x in r["candidates"])
            hi=max(x["film_layer_relative_H"][c] for x in r["candidates"])
            self.assertEqual(item["witnessed_lower_bound_on_H_span"],hi-lo)
            self.assertAlmostEqual(item["witnessed_delta_EV"],math.log2(hi/lo))
            self.assertAlmostEqual(item["witnessed_delta_log10H"],math.log10(hi/lo))

    def test_hard_rejects_missing_support_spectral_input_and_nonphysical_anchor(self):
        changes=(
            (lambda s:s["anchor"]["values"].__setitem__(0,-.1),"finite"),
            (lambda s:s["anchor"]["values"].__setitem__(2,float("nan")),"finite"),
            (lambda s:s["anchor"]["values"].__setitem__(2,1.01),"finite"),
            (lambda s:s["anchor"]["values"].__setitem__(2,.95),"smoothness"),
            (lambda s:s["anchor"].update(unit="sRGB"),"physical reflectance"),
            (lambda s:s["camera"].update(representation="band_effective"),"sampled spectral curve"),
            (lambda s:s["camera"].update(provenance="unknown"),"provenance"),
            (lambda s:s["film"].update(unit="CCT"),"responsivity"),
            (lambda s:s["illuminant"].update(support_nm=[390,700]),"not covered"),
            (lambda s:s["illuminant"].update(min_feature_nm=2),"too coarse"),
            (lambda s:s["camera"].update(wavelength_nm=[x+1 for x in s["wavelength_nm"]]),"shifted"),
            (lambda s:s.update(scene_model="transmissive"),"nonfluorescent"),
        )
        for fn,msg in changes:
            with self.subTest(msg=msg):
                s=fixture()
                fn(s)
                with self.assertRaisesRegex(Invalid,msg):
                    run(s)

    def test_cli_report_csv_and_diagnostic_exit(self):
        with tempfile.TemporaryDirectory() as t:
            folder=Path(t)
            p=folder/"manifest.json"
            p.write_text(json.dumps(fixture()))
            out=folder/"output.json"
            table=folder/"spectra.csv"
            args=[str(p),"--out",str(out),"--csv",str(table)]
            with redirect_stdout(io.StringIO()):self.assertEqual(main(args),0)
            r=json.loads(out.read_text())
            with table.open() as f:
                lines=list(csv.reader(f))
            self.assertEqual(len(lines),len(r["sampling"]["wavelength_nm"])+1)
            self.assertEqual(lines[0][1:],[x["id"] for x in r["candidates"]])
            self.assertNotIn(t,out.read_text())
            with redirect_stderr(io.StringIO()):self.assertEqual(main(args),2)
            dead=fixture()
            dead["camera"]["channels"]["g"]=dead["camera"]["channels"]["r"]
            p.write_text(json.dumps(dead))
            with redirect_stdout(io.StringIO()):
                self.assertEqual(main([str(p),"--out",str(folder/"diag.json")]),3)


if __name__=="__main__":
    unittest.main()
