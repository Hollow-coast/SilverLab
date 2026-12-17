import copy
import csv
import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from reaction_diffusion import Invalid, run_bytes
from reaction_diffusion_fixture import experiment


def run(data):
    return run_bytes(json.dumps(data,allow_nan=True).encode())


def max_error(a,b):
    return max(abs(x-y) for x,y in zip(a,b))


class Solver(unittest.TestCase):
    def test_two_closed_diffusion_eigenmodes_and_zero_product(self):
        x=experiment("cosine",cells=96,dx=.25,dt=.01,steps=70,stride=15)
        x["parameters"].update(d_a=.13,d_b=.21)
        o=run(x)
        for field,m,mean in (("a",3,.48),("b",5,.23)):
            r=x["parameters"]["d_"+field]*.01/.25**2
            # Independently diagonalize the cell-centred zero-flux Laplacian,
            # then apply the explicit discrete evolution multiplier (not continuum).
            mult=(1-4*r*math.sin(m*math.pi/(2*96))**2)**70
            truth=[mean+(u-mean)*mult for u in x["initial"][field]]
            self.assertLess(max_error(truth,o["final"][field]),2e-14)
            self.assertLess(abs(sum(x["initial"][field])-sum(o["final"][field])),2e-12)
        self.assertEqual(o["final"]["p"],[0.]*96)
        self.assertEqual(o["trace"][-1]["step"],70)
        self.assertEqual(o["ledger"]["closed_boundary_flux_integral"],0.)
        self.assertEqual(o["grid"]["x"][:2],[.125,.375])

    def test_cfl_boundary_and_no_periodic_across_end(self):
        x=experiment("flat",cells=12,dx=.25,dt=.125,steps=1,stride=1)
        x["parameters"].update(d_a=.25,d_b=0.,k=0.,kappa=0.)
        x["initial"]["a"]=[1.]+[0.]*11
        o=run(x)
        self.assertEqual(o["method"]["diffusion_cfl"]["d_a"],.5)
        self.assertEqual(o["final"]["a"],[.5,.5]+[0.]*10)
        x["parameters"]["d_a"]+=1e-8
        with self.assertRaisesRegex(Invalid,"CFL"):
            run(x)

    def test_uniform_kinetics_closed_equal_and_two_limiting_reagents(self):
        # Positive A+nu*S invariants plus logistic solution expressed with mass-action ratio.
        for s,a,k,nu,t in ((.67,.67,1.45,1.,1.3),(.31,.89,1.2,1.,1.),(.89,.31,1.2,1.,1.),
                             (.7,.22,1.4,.5,.9),(.7,.22,1.4,0.,.9)):
            with self.subTest(s=s,a=a,nu=nu):
                dt=.01
                steps=round(t/dt)
                x=experiment("flat",cells=5,dx=.4,dt=dt,steps=steps,stride=7)
                x["parameters"].update(k=k,alpha=0.,nu=nu)
                x["initial"].update(s=[s]*5,a=[a]*5)
                if nu==0:
                    ref=s*math.exp(-k*a*t)
                else:
                    b=a-nu*s
                    if b==0:
                        ref=s/(1+k*nu*s*t)
                    else:
                        ratio=(s/a)*math.exp(-k*b*t)
                        ref=b*ratio/(1-nu*ratio)
                o=run(x)
                self.assertLess(max_error(o["final"]["s"],[ref]*5),3e-14)
                self.assertLess(max_error(o["final"]["a"],[a-nu*(s-ref)]*5),3e-14)
                self.assertLess(max(abs(v) for v in o["final"]["delta_p"]),2e-15)
                self.assertAlmostEqual(o["final"]["p"][2],s-ref,places=13)

    def test_loss_reservoir_exact_and_no_available_reactant(self):
        for z in ("a","s"):
            x=experiment("flat",cells=10,dx=.2,dt=.06,steps=30,stride=8)
            x["initial"].update({z:[0.]*10,"b":[.64]*10})
            x["parameters"].update(kappa=1.21)
            o=run(x)
            e=.64*math.exp(-1.21*1.8)
            self.assertEqual(o["final"]["p"],[0.]*10)
            self.assertLess(max_error(o["final"]["b"],[e]*10),2e-15)
            self.assertLess(max_error(o["final"]["b_decay_integrated"],[.64-e]*10),2e-15)
            self.assertAlmostEqual(o["ledger"]["final"]["b_plus_decay_minus_eta_p"],1.28,14)

    def test_flat_and_no_diffusion_match_independent_point_baselines(self):
        f=run(experiment("flat"))
        d=run(experiment("closed-local"))
        self.assertEqual(f["final"]["delta_p"],[0.]*160)
        self.assertEqual(d["final"]["delta_p"],[0.]*160)
        self.assertNotEqual(d["final"]["p"][0],d["final"]["p"][-1])

    def test_edge_mirror_positivity_and_integral_ledgers(self):
        x=experiment("edge")
        z=copy.deepcopy(x)
        z["initial"]={k:list(reversed(v)) for k,v in z["initial"].items()}
        a,b=run(x),run(z)
        for key,v in a["final"].items():
            self.assertLess(max_error(v,reversed(b["final"][key])),2e-14)
        local_silver=[s+p for s,p in zip(a["final"]["s"],a["final"]["p"])]
        self.assertLess(max_error(local_silver,x["initial"]["s"]),2e-15)
        self.assertGreater(max(a["final"]["delta_p"]),.005)
        self.assertLess(min(a["final"]["delta_p"]),-.005)
        self.assertTrue(all(v>=0 for v in a["ledger"]["min_observed_every_step"].values()))
        self.assertTrue(all(abs(v)<5e-14 for v in a["ledger"]["max_abs_residuals_sampled"].values()))
        self.assertEqual(a["scope"],"synthetic dimensionless material fields; no optical density, colour or stock calibration")
        self.assertFalse(a["measured_stock"])
        self.assertIsNone(a["traceable_uncertainty"])

    def test_strips_resolve_distinct_widths_and_temporal_spatial_convergence(self):
        coarse=run(experiment("strips",cells=160,dx=.05,dt=.01,steps=150))
        half=run(experiment("strips",cells=160,dx=.05,dt=.005,steps=300))
        quarter=run(experiment("strips",cells=160,dx=.05,dt=.0025,steps=600))
        fine=run(experiment("strips",cells=320,dx=.025,dt=.0025,steps=600))
        a,b,c,d=[o["final"]["delta_p"] for o in (coarse,half,quarter,fine)]
        dt1,dt2=max_error(a,b),max_error(b,c)
        self.assertLess(dt1,8e-4)
        self.assertLess(dt2,.6*dt1)
        fine_average=[(.5*d[i]+.5*d[i+1]) for i in range(0,len(d),2)]
        self.assertLess(max_error(c,fine_average),.007)
        # At high-exposure centres, width matters: narrow gets fresh developer
        # and less product than the broad strip in this constructed example.
        self.assertGreater(c[25],c[61]+.004)
        self.assertGreater(c[61],c[111]+.004)

    def test_input_rejects_source_boundary_units_overflow_and_nonlinearity(self):
        original=experiment("flat")
        mutations=[
            ("provenance","measurements"),("units","micrometre_second"),("boundary","periodic"),
            ("schema","silverlab.reaction-diffusion/9"),("evidence_id","secret/unknown"),
            ("grid",{"cells":4096,"dx":.125}),
            ("time",{"dt":.01,"steps":4000000,"trace_every":1}),
            ("initial",{"s":[-1.]*160,"a":[.7]*160,"b":[0.]*160}),
            ("initial",{"s":[.5]*160,"a":[.7]*160,"b":[math.nan]*160}),
        ]
        for field,value in mutations:
            with self.subTest(field=field,value=str(value)[:50]):
                x=copy.deepcopy(original);x[field]=value
                with self.assertRaises(Invalid): run(x)
        for parameter,v,message in (("k",-1.,"finite"),("k",math.inf,"finite"),("d_a",True,"finite"),
                                    ("d_a",1.,"CFL"),("k",20.,"budget")):
            x=copy.deepcopy(original)
            x["parameters"][parameter]=v
            if message=="budget":
                x["time"]["dt"]=.1
                x["parameters"].update(d_a=0.,d_b=0.)
            with self.subTest(parameter=parameter,v=v),self.assertRaisesRegex(Invalid,message):
                run(x)
        with self.assertRaisesRegex(Invalid,"duplicate"):
            run_bytes(b'{"schema":"a","schema":"b"}')
        with self.assertRaisesRegex(Invalid,"budget"):
            run_bytes(b" "*550000)

    def test_cli_actual_json_csv_and_refuses_overwrite(self):
        path=Path(__file__).with_name("reaction_diffusion.py")
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)
            manifest=dest/"input.json"
            manifest.write_text(json.dumps(experiment("edge")))
            args=[sys.executable,str(path),str(manifest),"--out",str(dest/"out.json"),
                  "--profiles",str(dest/"fields.csv"),"--trace",str(dest/"time.csv")]
            r=subprocess.run(args,capture_output=True,text=True)
            self.assertEqual(r.returncode,0,r.stderr)
            self.assertIn("model_complete",r.stdout)
            out=json.loads((dest/"out.json").read_text())
            with (dest/"fields.csv").open(newline="") as f:
                profile=list(csv.DictReader(f))
            with (dest/"time.csv").open(newline="") as f:
                trace=list(csv.DictReader(f))
            self.assertEqual(len(profile),160)
            self.assertEqual(len(trace),11)
            self.assertEqual(float(profile[79]["final_delta_p"]),out["final"]["delta_p"][79])
            self.assertEqual(float(trace[-1]["mass_p"]),out["ledger"]["final"]["p"])
            initial_bytes=(dest/"out.json").read_bytes()
            self.assertEqual(subprocess.run(args,capture_output=True).returncode,2)
            self.assertEqual((dest/"out.json").read_bytes(),initial_bytes)


if __name__=="__main__":
    unittest.main()
