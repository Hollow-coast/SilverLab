#!/usr/bin/env python3
"""Bounded closed 1-D reaction/diffusion reference: no stock calibration or optical density."""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import sys

SCHEMA = "silverlab.reaction-diffusion/1"
RESULT = "silverlab.reaction-diffusion-result/1"
UNITS = "dimensionless"
BOUNDARY = "closed_no_flux"
ORIGINS = {"synthetic", "numerical_control"}
MAX_INPUT = 512 * 1024
MAX_CELLS = 2048
MAX_STEPS = 20000
MAX_UPDATES = 2_000_000
MAX_TRACE_ROWS = 1001
CFL = 0.5
REACTION_STEP = 0.25
PARAMS = ("k", "alpha", "nu", "eta", "kappa", "d_a", "d_b")
TOKEN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")


class Invalid(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise Invalid(message)


def reject_duplicates(items):
    data = dict(items)
    require(len(items) == len(data), "duplicate JSON field")
    return data


def exact(data, fields, label):
    require(isinstance(data, dict) and data.keys() == set(fields),
            f"{label} requires exactly {', '.join(fields)}")
    return data


def finite(value, lo, hi, label):
    require(type(value) in (float, int) and lo <= value <= hi and math.isfinite(value),
            f"{label} must be finite in {lo:g}..{hi:g}")
    return float(value)


def integer(value, lo, hi, label):
    require(type(value) is int and lo <= value <= hi, f"{label} must be integer in {lo}..{hi}")
    return value


def parse(data):
    require(0 < len(data) <= MAX_INPUT, "input missing or exceeds byte budget")
    x = exact(json.loads(data, object_pairs_hook=reject_duplicates),
              ("schema", "provenance", "evidence_id", "units", "boundary",
               "grid", "time", "parameters", "initial"), "input")
    require(x["schema"] == SCHEMA, "expected " + SCHEMA)
    require(x["units"] == UNITS, "only dimensionless concentrations, length and time are supported")
    require(x["boundary"] == BOUNDARY, "only closed_no_flux is implemented")
    require(isinstance(x["provenance"], str) and x["provenance"] in ORIGINS,
            "this pilot accepts only synthetic or numerical_control provenance")
    require(isinstance(x["evidence_id"], str) and TOKEN.fullmatch(x["evidence_id"]),
            "provide a 1..64-character evidence_id token")
    g = exact(x["grid"], ("cells", "dx"), "grid")
    t = exact(x["time"], ("dt", "steps", "trace_every"), "time")
    n = integer(g["cells"], 3, MAX_CELLS, "cells")
    dx = finite(g["dx"], 1e-6, 10.0, "dx")
    dt = finite(t["dt"], 1e-9, .5, "dt")
    steps = integer(t["steps"], 1, MAX_STEPS, "steps")
    stride = integer(t["trace_every"], 1, steps, "trace_every")
    require(steps*n <= MAX_UPDATES, "cells × steps exceeds update budget")
    require(1+(steps+stride-1)//stride <= MAX_TRACE_ROWS, "trace exceeds row budget")
    p = exact(x["parameters"], PARAMS, "parameters")
    p = {key: finite(p[key], 0.0, 20.0, key) for key in PARAMS}
    init = exact(x["initial"], ("s", "a", "b"), "initial")
    for name in ("s", "a", "b"):
        profile = init[name]
        require(isinstance(profile, list) and len(profile) == n, f"initial {name} must have cells samples")
        init[name] = [finite(v, 0.0, 1.0, "initial " + name) for v in profile]
    r = {key: p[key]*dt/(dx*dx) for key in ("d_a", "d_b")}
    require(max(r.values()) <= CFL, "explicit diffusion CFL requires each D*dt/dx^2 <= 0.5")
    stiffness = dt * max(p["k"]*max(init["a"]), p["k"]*p["nu"]*max(init["s"]), p["kappa"])
    require(stiffness <= REACTION_STEP, "reduce dt: dimensionless reaction/depletion/decay budget exceeds 0.25")
    return x, n, dx, dt, steps, stride, p, init, r, stiffness


def diffuse(v, r):
    """Explicit FVM: a symmetric two-point face flux and zero end faces, in equivalent convex form."""
    if r == 0:
        return v
    end, inside = 1-r, 1-2*r
    # Equal adjacent states give zero-flux exactly, even with rounding.
    out = [v[0] if v[0] == v[1] else end*v[0]+r*v[1]]
    out.extend(c if l == c == h else inside*c+r*(l+h) for l,c,h in zip(v, v[1:], v[2:]))
    out.append(v[-1] if v[-1] == v[-2] else end*v[-1]+r*v[-2])
    return out


def reaction_step(s, a, b, dt, k, alpha, nu, eta, fraction_decay):
    """After exact B decay, freeze this B in k/(1+alpha B) for an exact local extent."""
    removed = fraction_decay*b
    b -= removed
    if not s or not a or not k:
        return s, a, b, 0., removed
    rate_dt = k*dt/(1+alpha*b)
    if nu == 0:
        progress = -math.expm1(-rate_dt*a)
        extent = progress*s
        s = s-extent
    else:
        equivalent = nu*s
        excess = abs(a-equivalent)
        active = min(a, equivalent)
        z = rate_dt*excess
        u = -math.expm1(-z)
        local = rate_dt*(u/z if z else 1.0)
        coupled = local*active
        progress = (u+coupled)/(1+coupled)
        # A and S both use the same reacted fraction of the limiting reagent.
        # Compute loss in the limiting currency directly to keep positivity at FP endpoints.
        if a < equivalent:
            extent = (a/nu)*progress
            debit = a*progress
        else:
            extent = s*progress
            debit = equivalent*progress
        s -= extent
        a -= debit
    return s, a, b+eta*extent, extent, removed


def run_bytes(data):
    cfg,n,dx,dt,steps,stride,p,init,r,stiffness = parse(data)
    S,A,B = (init[k][:] for k in ("s","a","b"))
    P, W = [0.]*n, [0.]*n
    # Local uniform controls deduplicate exact same starting triples and never diffuse.
    index = {}
    refs, site = [], []
    for s,a,b in zip(S,A,B):
        key = s,a,b
        ref = index.get(key)
        if ref is None:
            ref = index[key] = len(refs)
            refs.append((s,a,b,0.))
        site.append(ref)
    total = lambda values: dx*math.fsum(values)
    reservoir = {"s_plus_p":total(S),"a_plus_nu_p":total(A),"b_plus_decay_minus_eta_p":total(B)}
    min_observed = {k:float("inf") for k in ("s","p","a","b","b_decay_integrated")}
    max_residual = {key:0. for key in reservoir}
    snapshots = []
    frac_decay = -math.expm1(-p["kappa"]*dt)
    advance = lambda s,a,b: reaction_step(s,a,b,dt,p["k"],p["alpha"],p["nu"],p["eta"],frac_decay)
    def capture(t):
        uniform = [refs[i][3] for i in site]
        delta = [v-u for v,u in zip(P,uniform)]
        sp,ap,bp = reservoir.keys()
        mass = {
            "s":total(S), "p":total(P), "a":total(A), "b":total(B), "b_decay_integrated":total(W),
            sp: total(s+v for s,v in zip(S,P)),
            ap: total(a+p["nu"]*v for a,v in zip(A,P)),
            bp: total(math.fsum((b,w,-p["eta"]*v)) for b,w,v in zip(B,W,P)),
        }
        excess = {key: mass[key]-v for key,v in reservoir.items()}
        for key,v in excess.items():
            max_residual[key] = max(max_residual[key],abs(v))
        snapshots.append({
            "step":t, "time":t*dt,
            **{f"mass_{k}":mass[k] for k in ("s","p","a","b","b_decay_integrated")},
            **{f"residual_{k}":v for k,v in excess.items()},
            "min_delta_p":min(delta), "max_delta_p":max(delta),
            "max_abs_delta_p":max(map(abs,delta)),
        })
        return uniform,delta,mass,excess
    def nonnegative():
        for key,v in zip(("s","p","a","b","b_decay_integrated"),(S,P,A,B,W)):
            local_min = min(v)
            require(local_min >= 0. and math.isfinite(max(v)), "nonfinite or negative solver state")
            min_observed[key] = min(min_observed[key],local_min)
    nonnegative()
    capture(0)
    for step in range(1,steps+1):
        A,B = diffuse(A,r["d_a"]),diffuse(B,r["d_b"])
        for i,(s,a,b) in enumerate(zip(S,A,B)):
            S[i],A[i],B[i],extent,removed = advance(s,a,b)
            P[i] += extent
            W[i] += removed
        for i,(s,a,b,produced) in enumerate(refs):
            rs,ra,rb,extent,_ = advance(s,a,b)
            refs[i] = rs,ra,rb,produced+extent
        nonnegative()
        if step==steps or step%stride==0:
            uniform,delta,mass,excess = capture(step)
    conservation_tol = {k:2e-11*max(1.,abs(v)) for k,v in reservoir.items()}
    require(all(max_residual[k] <= tol for k,tol in conservation_tol.items()),
            "conservation residual beyond arithmetic tolerance")
    return {
        "schema":RESULT, "status":"model_complete",
        "input_sha256":hashlib.sha256(data).hexdigest(),
        "provenance":cfg["provenance"], "evidence_id":cfg["evidence_id"],
        "units":UNITS, "boundary":BOUNDARY, "measured_stock":False, "traceable_uncertainty":None,
        "scope":"synthetic dimensionless material fields; no optical density, colour or stock calibration",
        "grid":{"cells":n,"dx":dx,"x":[(i+.5)*dx for i in range(n)]},
        "time":{"dt":dt,"steps":steps,"trace_every":stride,"end":dt*steps},
        "parameters":p,
        "method":{"diffusion":"conservative explicit finite volume, nearest cell face, no end flux",
                  "reaction":"exact product decay then analytic bounded local kAS/(1+alpha B), freezing B within step",
                  "splitting":"first order; diffusion, product decay, local production",
                  "diffusion_cfl":r,"cfl_limit":CFL,
                  "local_step_bound_value":stiffness,"local_step_bound_limit":REACTION_STEP},
        "initial":init,
        "final":{"s":S,"p":P,"a":A,"b":B,"b_decay_integrated":W,"uniform_p":uniform,"delta_p":delta},
        "ledger":{"initial_invariants":reservoir,"final":mass,"final_residuals":excess,
                  "max_abs_residuals_sampled":max_residual,"arithmetic_bounds":conservation_tol,
                  "min_observed_every_step":min_observed,"closed_boundary_flux_integral":0.},
        "trace":snapshots,
    }


PROFILE_KEYS=("s","p","a","b","b_decay_integrated","uniform_p","delta_p")


def write_csv(dst, columns, rows):
    with dst.open("x",encoding="utf8",newline="") as f:
        w=csv.writer(f)
        w.writerow(columns)
        w.writerows(rows)


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",required=True,type=Path)
    p.add_argument("--profiles",type=Path)
    p.add_argument("--trace",type=Path)
    a=p.parse_args(argv)
    try:
        outputs=[n.resolve() for n in (a.out,a.profiles,a.trace) if n is not None]
        require(len(outputs)==len(set(outputs)) and not any(n.exists() for n in outputs),
                "use fresh distinct output files")
        require(a.out.suffix==".json" and all(not f or f.suffix==".csv" for f in (a.profiles,a.trace)),
                "use a .json report and optional .csv outputs")
        require(all(n.parent.is_dir() for n in outputs),"create output folders first")
        with a.manifest.open("rb") as f:
            data=f.read(MAX_INPUT+1)
        result=run_bytes(data)
        with a.out.open("x",encoding="utf8") as f:
            json.dump(result,f,allow_nan=False,indent=2)
            f.write("\n")
        if a.profiles:
            write_csv(a.profiles,("x","initial_s","initial_a","initial_b",*("final_"+k for k in PROFILE_KEYS)),
                      zip(result["grid"]["x"],*(result["initial"][k] for k in ("s","a","b")),
                          *(result["final"][k] for k in PROFILE_KEYS)))
        if a.trace:
            rows=result["trace"]
            write_csv(a.trace,rows[0].keys(),(row.values() for row in rows))
        print(f"{result['status']}: {len(result['trace'])} time samples; ΔP max abs {result['trace'][-1]['max_abs_delta_p']:.8g}")
        return 0
    except Invalid as e:
        print(f"Reaction-diffusion input or model rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,ValueError,TypeError,RecursionError):
        print("Reaction-diffusion rejected: invalid JSON, number or destination",file=sys.stderr)
    return 2


if __name__=="__main__":
    sys.exit(main())
