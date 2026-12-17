"""Analytical scanner tests: these are not film scans or measured hardware."""
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
import math
from pathlib import Path
import tempfile
import unittest

from spectral_scan import analyze, Invalid, main, CHANNELS
from spectral_scan_fixture import fixture, reference


def read(spec):
    return analyze(json.dumps(spec).encode())


def cases(report, index=0, key="transmission_over_clear"):
    return tuple(report["captures"][index]["channels"][c][key] for c in CHANNELS)


def mul(a,b):
    v=[0.]*(len(a)+len(b)-1)
    for i,x in enumerate(a):
        for j,y in enumerate(b):
            v[i+j]+=x*y
    return v


class SpectralScanTest(unittest.TestCase):
    def test_constant_density_and_clear_are_invariant_to_lamp_and_channel(self):
        for d in (0.,.42,2.4):
            with self.subTest(d=d):
                spec=fixture()
                n=spec["negative"]
                n.update(density=[d]*len(spec["wavelength_nm"]),base_fog={"kind":"absent"})
                r=read(spec)
                for a in range(3):
                    for ratio in cases(r,a):
                        self.assertAlmostEqual(ratio,10**(-d),places=14)
                    for dc in cases(r,a,"density_scan"):
                        self.assertAlmostEqual(dc,d,places=13)

    def test_chromatic_negative_is_not_resimulated_under_a_new_source(self):
        spec=fixture()
        before=deepcopy(spec["negative"])
        r=read(spec)
        self.assertEqual(spec["negative"],before)
        n=r["negative"]["absolute_density_sha256"]
        self.assertTrue(all(c["negative_sha256"]==n for c in r["captures"]))
        self.assertTrue(all(c["claim_scope"]=="contains_synthetic" for c in r["captures"]))
        self.assertGreater(max(abs(a-b) for a,b in zip(cases(r,0),cases(r,1))),.02)
        self.assertIsNone(r["absolute_photon_count"])
        self.assertIsNone(r["traceable_uncertainty"])

    def test_energy_photon_equivalence_and_reverse_receiver_unit(self):
        s=fixture()
        a=read(s)
        for x,y in zip(cases(a,1),cases(a,2)):
            self.assertAlmostEqual(x,y,places=14)
        self.assertEqual([c["wavelength_conversion_exponent"] for c in a["captures"]],[1,1,0])
        converted=deepcopy(s)
        wavelengths=converted["wavelength_nm"]
        receiver=converted["receivers"][0]
        receiver["unit"]="relative_response_per_energy"
        for c in receiver["channels"].values():
            c["values"]=[r*w/550. for r,w in zip(c["values"],wavelengths)]
        b=read(converted)
        self.assertEqual([c["wavelength_conversion_exponent"] for c in b["captures"]],[0,0,-1])
        for i in range(3):
            for x,y in zip(cases(a,i),cases(b,i)):
                self.assertAlmostEqual(x,y,places=14)

    def test_analytic_polynomial_density_and_quadrature(self):
        s=fixture()
        lam=s["wavelength_nm"]
        base,top=lam[0]/700,lam[-1]/700
        e=[.23,.7]; t=[.10,.60,.08]
        receivers={"r":[.8,-.13],"g":[.3,.2,.12],"b":[.24,.18,-.04,.13]}
        poly=lambda co,x:sum(v*x**k for k,v in enumerate(co))
        integ=lambda co:sum(v*(top**(k+1)-base**(k+1))/(k+1) for k,v in enumerate(co))
        s["negative"].update(base_fog={"kind":"absent"},density=[-math.log10(poly(t,w/700)) for w in lam])
        s["illuminants"][0].update(unit="relative_photons_per_nm",values=[poly(e,w/700) for w in lam])
        s["captures"]=s["captures"][:1]
        for c,r in receivers.items():
            s["receivers"][0]["channels"][c]["values"]=[poly(r,w/700) for w in lam]
        a=cases(read(s),0)
        for c,result in zip(CHANNELS,a):
            weights=mul(e,receivers[c])
            truth=integ(mul(weights,t))/integ(weights)
            self.assertAlmostEqual(result,truth,delta=6e-7)

    def test_narrowband_absorption_and_resolution(self):
        s=fixture()
        lam=s["wavelength_nm"]
        a=s["illuminants"][0]
        a.update(unit="relative_photons_per_nm",support_nm=[545,555],min_feature_nm=8,
                 values=[max(0.,1-abs(x-550)/5) for x in lam])
        s["negative"].update(base_fog={"kind":"absent"},min_feature_nm=8,
                             density=[.82 if 545<=x<=555 else .04 for x in lam])
        s["captures"]=s["captures"][:1]
        self.assertTrue(all(abs(v-.82)<1e-13 for v in cases(read(s),0,"density_scan")))
        wide1,wide2=read(fixture(1)),read(fixture(2))
        self.assertLess(max(abs(x-y) for x,y in zip(cases(wide1,1),cases(wide2,1))),.0002)
        for step in (4,5):
            with self.assertRaisesRegex(Invalid,"too coarse"):
                read(fixture(step))

    def test_base_fog_role_is_explicit_and_never_double_applied(self):
        s=fixture()
        original=read(s)
        n=s["negative"]
        n.update(density_kind="net_of_base_fog",
                 density=[a-b for a,b in zip(n["density"],n["base_fog"]["density"])])
        net=read(s)
        for i in range(3):
            for a,b in zip(cases(original,i),cases(net,i)):
                self.assertAlmostEqual(a,b,places=14)
        self.assertFalse(original["negative"]["base_fog"]["applied_to_get_absolute"])
        self.assertTrue(net["negative"]["base_fog"]["applied_to_get_absolute"])
        self.assertTrue(all(t is not None for t in cases(net,0,"base_density_scan")))
        n.update(base_fog={"kind":"absent"})
        with self.assertRaisesRegex(Invalid,"needs explicit base"):
            read(s)
        s=fixture()
        s["negative"]["base_fog"]["density"]=[11.]*len(s["wavelength_nm"])
        with self.assertRaisesRegex(Invalid,"exceeds absolute"):
            read(s)

    def test_matched_dark_open_forward_projection_and_scope(self):
        s=fixture()
        capture=s["captures"][0]
        ref={"kind":"matched_linear_dn","unit":"linear_dn","provenance":"synthetic",
             "attested_same_settings":True,"evidence_id":"fixture-dark-open",
             "illuminant_id":capture["illuminant_id"],"receiver_id":capture["receiver_id"],
             "white_dn":4095,"dark_dn":{"r":65,"g":73,"b":66},
             "clear_dn":{"r":3800,"g":3350,"b":3600}}
        capture["reference"]=ref
        report=read(s)
        for c,signal in zip(CHANNELS,cases(report)):
            p=report["captures"][0]["channels"][c]["predicted_linear_dn"]
            self.assertAlmostEqual(p,ref["dark_dn"][c]+(ref["clear_dn"][c]-ref["dark_dn"][c])*signal)
        self.assertIsNone(report["absolute_photon_count"])
        for mode in ("different source","saturated","zero denom","unmatched settings"):
            b=deepcopy(s)
            r=b["captures"][0]["reference"]
            if mode=="different source":r["illuminant_id"]="another"
            elif mode=="saturated":r["clear_dn"]["r"]=4095
            elif mode=="zero denom":r["clear_dn"]["g"]=r["dark_dn"]["g"]
            else:r["attested_same_settings"]=False
            with self.subTest(mode=mode), self.assertRaises(Invalid):
                read(b)

    def test_hard_stops_for_unsupported_or_missing_spectrum(self):
        caseslist=(
            (lambda s:s["illuminants"][0].update(support_nm=[370,750]),"not covered"),
            (lambda s:s["receivers"][0]["channels"]["g"].update(support_nm=[390,790]),"not covered"),
            (lambda s:s["illuminants"][0].update(support_nm=[381,780]),"nonzero.*outside"),
            (lambda s:s["negative"].update(wavelength_nm=[v+1 for v in s["wavelength_nm"]]),"shifted"),
            (lambda s:s["passband"].update(band_nm=[390,780]),"endpoints"),
            (lambda s:s["illuminants"][0]["values"].__setitem__(1,-.1),"finite"),
            (lambda s:s["negative"]["density"].__setitem__(0,float("nan")),"finite"),
            (lambda s:s["illuminants"][0].update(values=[0.]*len(s["wavelength_nm"])),"no nonzero"),
            (lambda s:s["receivers"][0]["channels"].pop("g"),"r,g,b"),
            (lambda s:s["illuminants"][0].update(unit="RGB"),"radiometric unit"),
            (lambda s:s["illuminants"][0].update(provenance="measurement_supplied"),"test identity"),
            (lambda s:s["captures"][0].update(reference={}),"compatible clear/dark"),
            (lambda s:s["captures"][0]["reference"].update(dark_dn={"r":64,"g":65,"b":66}),"ambiguous reference"),
            (lambda s:s["captures"].append(dict(s["captures"][0])),"duplicate capture"),
        )
        for mutate,reason in caseslist:
            with self.subTest(reason=reason):
                s=fixture()
                mutate(s)
                with self.assertRaisesRegex(Invalid,reason):
                    read(s)

    def test_empty_channel_overlap_even_when_profiles_have_signal(self):
        s=fixture()
        s["illuminants"][0].update(values=[float(x<425) for x in s["wavelength_nm"]],support_nm=[380,424])
        s["receivers"][0]["channels"]["r"].update(
            values=[float(x>600) for x in s["wavelength_nm"]],support_nm=[601,780])
        with self.assertRaisesRegex(Invalid,"overlap below floor"):
            read(s)

    def test_cli_is_bounded_and_does_not_overwrite_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            d=Path(tmp)
            p=d/"input.json"; out=d/"out.json"; c=d/"out.csv"
            p.write_text(json.dumps(fixture()))
            args=[str(p),"--out",str(out),"--csv",str(c)]
            with redirect_stdout(io.StringIO()):
                self.assertEqual(main(args),0)
            report=json.loads(out.read_text())
            self.assertEqual(report["input_sha256"],hashlib.sha256(p.read_bytes()).hexdigest())
            self.assertNotIn(tmp,out.read_text())
            self.assertEqual(len(c.read_text().splitlines()),10)
            with redirect_stderr(io.StringIO()):
                self.assertEqual(main(args),2)
                p.write_bytes(b" "*(2*1024*1024+1))
                self.assertEqual(main([str(p),"--out",str(d/"oversized.json")]),2)
            self.assertFalse((d/"oversized.json").exists())


if __name__=="__main__":
    unittest.main()
