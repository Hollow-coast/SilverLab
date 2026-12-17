#!/usr/bin/env python3
"""Paired HP5+ transmittance densities. No coefficients are exported to the app."""
import argparse
import csv
import hashlib
import io
import json
import math
from pathlib import Path
import re
import statistics
import sys

SCHEMA = "silverlab.callier/1"
GEOMETRIES = ("diffuse", "directed")
ROLES = ("dark", "open", "sample")
FIELDS = (
    "geometry", "repeat", "patch", "role", "frame_id", "frame_sha256",
    "config_id", "exposure_s", "gain", "temperature_c", "x", "y", "w", "h",
    "mean_dn", "sd_dn", "min_dn", "max_dn", "clipped_pixels",
)
MAX_MANIFEST = 64 * 1024
MAX_CSV = 2 * 1024 * 1024
MAX_ROWS = 1800
TOKEN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
HEAD = re.compile(r"^[0-9a-f]{64}$")
D_RESOLUTION = .02               # conservative engineering ratio floor (not guaranteed instrument resolution)
QA_DENSITY_ERROR = .05          # engineering target for independent holdout, not a fit parameter
FALSE_NATIVE = re.compile(r"(synthetic|fixture|simulation|\bqa\b)", re.I)


class Rejected(ValueError):
    pass


def require(test, issue):
    if not test:
        raise Rejected(issue)


def finite(x, lo, hi, name):
    require(type(x) in (int, float) and math.isfinite(x) and lo <= x <= hi,
            f"invalid {name} (expected finite {lo}..{hi})")
    return float(x)


def token(x, name):
    require(isinstance(x, str) and TOKEN.fullmatch(x), f"invalid {name} token")
    return x


def text_field(x, name):
    require(isinstance(x, str) and 1 <= len(x.strip()) <= 128 and
            all(c >= " " and c != "\x7f" for c in x), f"invalid {name} evidence field")
    return x


def mapping(x, name):
    require(isinstance(x, dict), f"missing {name} object")
    return x


def read_bytes(path, bound):
    with path.open("rb") as f:
        data = f.read(bound + 1)
    require(0 < len(data) <= bound, "input exceeds byte budget or is empty")
    return data


def unique_object(pairs):
    result = {}
    for k, v in pairs:
        require(k not in result, "duplicate key in manifest")
        result[k] = v
    return result


def rect(values, limits, name, min_size):
    require(isinstance(values, list) and len(values) == 4, f"missing {name} rectangle")
    a, b, w, h = (finite(x, 0, max(limits), name) for x in values)
    require(w >= min_size and h >= min_size and a+w <= limits[0] and b+h <= limits[1],
            f"invalid {name} bounds")
    return (a, b, w, h)


def overlaps(a, b):
    return a[0] < b[0]+b[2] and b[0] < a[0]+a[2] and a[1] < b[1]+b[3] and b[1] < a[1]+a[3]


def parse_manifest(data):
    s = mapping(json.loads(data, object_pairs_hook=unique_object), "callier manifest")
    require(s.get("schema") == SCHEMA, f"expected {SCHEMA}")
    require(s.get("provenance") in ("synthetic", "measurement_supplied"), "declare experiment provenance")
    sample = mapping(s.get("sample"), "sample")
    for k in ("id", "batch"):
        token(sample.get(k), f"sample {k}")
    require(sample.get("stock") == "ILFORD HP5 PLUS", "pilot requires ILFORD HP5 PLUS")
    require(sample.get("same_strip_attested") is True, "same processed strip required")
    process = mapping(sample.get("process"), "development")
    for k in ("developer", "dilution", "agitation"):
        text_field(process.get(k), f"development {k}")
    finite(process.get("temperature_c"), 0, 60, "developer temperature")
    finite(process.get("minutes"), .1, 240, "development time")

    detector = mapping(s.get("detector"), "detector")
    for k in ("id", "mode", "channel"):
        token(detector.get(k), f"detector {k}")
    require(detector.get("encoding") == "linear_dn" and detector.get("auto_levels") is False and
            type(detector.get("gamma")) in (int, float) and detector["gamma"] == 1,
            "requires linear DN, gamma 1, no auto levels/ISP tone transform")
    for k in ("width_px", "height_px"):
        require(type(detector.get(k)) is int and 16 <= detector[k] <= 100_000, f"invalid detector {k}")
    finite(detector.get("white_dn"), 16, 2**32, "detector white code")
    lin = mapping(detector.get("linearity"), "linearity")
    require(lin.get("verified") is True, "unconfirmed detector linearity")
    evidence = token(lin.get("evidence_id"), "linearity evidence ID")
    finite(lin.get("max_deviation_fraction"), 0, .02, "linearity residual")
    span=lin.get("valid_dn")
    require(isinstance(span,list) and len(span)==2, "confirm the measured linear DN interval")
    v0,v1=(finite(x,0,detector["white_dn"],"verified linear DN interval") for x in span)
    require(v1>v0, "linear DN interval must be increasing")

    patches = s.get("patches")
    require(isinstance(patches, list) and 3 <= len(patches) <= 32, "require 3..32 film ROIs")
    by_patch = {}
    for p in patches:
        mapping(p, "patch")
        name = token(p.get("id"), "patch ID")
        require(name not in by_patch and p.get("split") in ("base_fog", "train", "holdout", "measure"),
                "duplicate patch ID or invalid split")
        zone = rect(p.get("region_mm"), (150, 150), "physical film ROI in mm", .1)
        require(not any(overlaps(zone, v["region_mm"]) for v in by_patch.values()), "overlapping film ROIs")
        by_patch[name] = p
    bf = [name for name, p in by_patch.items() if p["split"] == "base_fog"]
    require(len(bf) <= 1, "use one registered base+fog ROI, or none")

    setups = mapping(s.get("geometries"), "geometries")
    require(set(setups) == set(GEOMETRIES), "supply exactly diffuse and directed geometries")
    used_configs = set()
    for g in GEOMETRIES:
        cfg = mapping(setups[g], "geometry")
        for k in ("config_id", "source_id", "spectrum_id", "filter_id", "registration_id"):
            token(cfg.get(k), f"{g} {k}")
        require(cfg["config_id"] not in used_configs, "geometry configuration IDs must be distinct")
        used_configs.add(cfg["config_id"])
        finite(cfg.get("exposure_s"), .000001, 3600, "exposure")
        finite(cfg.get("gain"), .000001, 10000, "gain")
        finite(cfg.get("temperature_c"), -10, 60, "detector/bench temperature")
        finite(cfg.get("illumination_half_angle_deg"), .01, 90, "illumination acceptance")
        finite(cfg.get("collection_na"), .000001, 1, "detector-side collection NA in air")
        for k in ("aperture_mm", "source_distance_mm", "collection_distance_mm"):
            finite(cfg.get(k), .001, 100_000, k)
        require(cfg.get("registration_verified") is True, "ROI registration is not confirmed")
        smallest = min(min(p["region_mm"][2:]) for p in patches)
        finite(cfg.get("max_registration_error_mm"), 0, min(.2, .15*smallest), "registration error")
    a, b = setups["diffuse"], setups["directed"]
    require(all(a[k] == b[k] for k in ("source_id","spectrum_id","filter_id")),
            "source/spectrum/filter differ; not a matched geometry-only comparison")
    require(abs(a["temperature_c"]-b["temperature_c"]) <= 1 and
            a["illumination_half_angle_deg"] > b["illumination_half_angle_deg"],
            "geometry labels or temperatures are not comparable")
    if s["provenance"] == "measurement_supplied":
        identifiers = (sample["id"], sample["batch"], detector["id"], evidence, *(a[k] for k in ("source_id","spectrum_id")))
        require(not any(FALSE_NATIVE.search(x) for x in identifiers),
                "test-identified inputs cannot be reported as measurement_supplied")
    return s, by_patch, (bf[0] if bf else None)


def close(a, b):
    return math.isclose(a, b, rel_tol=1e-6, abs_tol=1e-9)


def numeric(row, key, lo, hi):
    return finite(float(row[key]), lo, hi, key)


def parse_roi_rows(data, s, patches):
    reader = csv.DictReader(io.StringIO(data.decode("utf-8-sig"), newline=""), strict=True)
    require(tuple(reader.fieldnames or ()) == FIELDS, "CSV header differs from v1 template")
    d = s["detector"]
    max_w, max_h = d["width_px"], d["height_px"]
    guard = {}
    seen_hashes = {}
    records = {}
    repeats = set()
    for count, row in enumerate(reader, 1):
        require(count <= MAX_ROWS, "CSV exceeds row budget")
        require(None not in row and all(isinstance(v,str) and len(v) <= 128 for v in row.values()),
                "malformed bounded CSV row")
        g, n, p, role = row["geometry"], token(row["repeat"], "repeat ID"), row["patch"], row["role"]
        require(g in GEOMETRIES and p in patches and role in ROLES, f"row {count}: unknown geometry, patch or role")
        spec = s["geometries"][g]
        item = g,n,p,role
        require(item not in records, f"row {count}: duplicate geometry/repeat/patch/role")
        require(row["config_id"] == spec["config_id"] and
                close(numeric(row,"exposure_s",.000001,3600),spec["exposure_s"]) and
                close(numeric(row,"gain",.000001,10000),spec["gain"]) and
                abs(numeric(row,"temperature_c",-10,60)-spec["temperature_c"]) <= .5,
                f"row {count}: unmatched acquisition conditions")
        # A single original can cover multiple patches, never two geometries,
        # reference roles or repetitions. A supplied digest adds content identity.
        id_ = token(row["frame_id"], "frame ID")
        digest = row["frame_sha256"]
        require(digest == "" or HEAD.fullmatch(digest), f"row {count}: malformed frame SHA-256")
        expect = g,n,role
        require(guard.setdefault(id_,(expect,digest)) == (expect,digest), f"row {count}: frame ID reused outside its acquisition")
        if digest:
            require(seen_hashes.setdefault(digest,id_) == id_, f"row {count}: duplicate frame payload under different IDs")
        if s["provenance"] == "measurement_supplied":
            require(not FALSE_NATIVE.search(id_), "test frame ID in supplied measurement")
        roi_px = [int(row[k]) for k in ("x","y","w","h")]
        rect(roi_px,(max_w,max_h),"detector ROI in pixels",16)
        mean = numeric(row,"mean_dn",0,d["white_dn"])
        sd = numeric(row,"sd_dn",0,d["white_dn"])
        low = numeric(row,"min_dn",0,d["white_dn"])
        high = numeric(row,"max_dn",0,d["white_dn"])
        require(int(row["clipped_pixels"]) == 0 and low > 0 and high < d["white_dn"],
                f"row {count}: clipped or touched a detector guard code")
        require(low <= mean <= high and sd <= high-low+1e-7, f"row {count}: inconsistent ROI statistics")
        linear_low,linear_high=d["linearity"]["valid_dn"]
        require(linear_low <= low <= high <= linear_high, f"row {count}: outside verified linear detector range")
        records[item] = {"frame_id":id_,"frame_sha256":digest or None,
                         "mean_dn":mean,"sd_dn":sd,"min_dn":low,"max_dn":high,"roi_px":roi_px,
                         "temperature_c":float(row["temperature_c"])}
        repeats.add(n)
    require(3 <= len(repeats) <= 12, "need 3..12 independent paired placements")
    for g in GEOMETRIES:
        for n in repeats:
            detector_rois = []
            for p in patches:
                q = [records.get((g,n,p,role)) for role in ROLES]
                require(all(q), "missing dark/open/sample for a paired geometry/repeat/patch")
                require(len({tuple(row["roi_px"]) for row in q}) == 1, "dark/open/sample ROI pixels must match within group")
                require(max(row["temperature_c"] for row in q)-min(row["temperature_c"] for row in q) <= .5,
                        "temperature drift within reference group")
                roi = q[0]["roi_px"]
                require(not any(overlaps(roi,r) for r in detector_rois), "distinct physical sample patches overlap in detector space")
                detector_rois.append(roi)
    return records, sorted(repeats)


def sample_density(dark, opn, sample, dark_mean_repeat_sd):
    denom = opn["mean_dn"]-dark["mean_dn"]
    numer = sample["mean_dn"]-dark["mean_dn"]
    floor_dn = max(1., 5*dark["sd_dn"], 5*dark_mean_repeat_sd)
    t = numer/denom if denom > 0 else None
    out = {"raw": {"dark":dark,"open":opn,"sample":sample}, "open_minus_dark_dn":denom,
           "sample_minus_dark_dn":numer, "floor_dn":floor_dn, "transmission":t,
           "density":None, "status":"ok"}
    if denom <= 0:
        out["status"] = "nonpositive_open_minus_dark"
    elif denom <= floor_dn:
        out["status"] = "open_below_floor"
    elif numer <= floor_dn:
        out["status"] = "sample_below_floor"
    elif t > 1:
        out["status"] = "transmission_above_one"
    else:
        out["density"] = -math.log10(t) if t < 1 else 0.
    return out


def density_repeat(rows):
    valid = [x for x in rows if x is not None]
    all_valid = len(valid) == len(rows)
    # Never promote a fit point by silently dropping a failed acquisition.
    return {"n":len(rows),"n_valid":len(valid), "mean":statistics.mean(valid) if all_valid else None,
            "repeat_sd":statistics.stdev(valid) if all_valid and len(valid) >= 2 else None}


def q_ratio(diffuse, directed):
    a, b = diffuse["mean"], directed["mean"]
    if a is None or b is None:
        return {"value":None,"status":"invalid_acquisition"}
    # One-pair repeatability, not the falsely precise SD/sqrt(n) of a systematic setup.
    if a <= max(D_RESOLUTION,3*(diffuse["repeat_sd"] or 0)) or b <= max(D_RESOLUTION,3*(directed["repeat_sd"] or 0)):
        return {"value":None,"status":"density_not_resolvable"}
    q = b/a
    return {"value":q,"status":"below_one_recheck_geometry_or_registration" if q < 1 else "ok"}


def compare_holdout(points):
    def point(p):
        return [p["d_total"][g]["mean"] for g in GEOMETRIES]
    prohibited = any(p["q_total"]["status"] == "below_one_recheck_geometry_or_registration"
                     for p in points if p["split"] in ("train","holdout"))
    train_points = [p for p in points if p["split"] == "train"]
    train = sorted([point(p) for p in train_points if p["q_total"]["status"]=="ok"])
    hold = [p for p in points if p["split"] == "holdout"]
    result = {"scope":"total density, own measured geometry only; no model shipped",
              "target_abs_error_d":QA_DENSITY_ERROR,"training_knots":train,"rows":[],
              "status":"unavailable","reason":None}
    if prohibited:
        result["reason"] = "geometry anomaly: Q below one"
        return result
    if len(train)!=len(train_points):
        result["reason"] = "a prescribed training step is not valid and resolved"
        return result
    if len(train)<4 or len(hold)<2:
        result["reason"] = "need at least 4 valid train and 2 independent holdout ladder steps"
        return result
    heldout_x = sorted(p["d_total"]["diffuse"]["mean"] for p in hold if p["q_total"]["status"]=="ok")
    if any(b-a < D_RESOLUTION for a,b in zip(heldout_x,heldout_x[1:])):
        result["reason"] = "holdout ladder steps are not resolved from one another"
        return result
    if any(x1-x0 < D_RESOLUTION or y1<=y0 for (x0,y0),(x1,y1) in zip(train,train[1:])):
        result["reason"] = "train set is not resolved and monotone"
        return result
    for p in hold:
        x,y = point(p)
        row = {"patch":p["id"],"diffuse_d":x,"directed_d":y,"predicted_directed_d":None,
               "signed_error_d":None,"identity_signed_error_d":None,"status":"invalid_acquisition"}
        if p["q_total"]["status"]=="ok":
            row["status"] = "outside_observed_support"
            if any(abs(x-tx)<D_RESOLUTION for tx,_ in train):
                row["status"] = "holdout_not_resolved_from_training"
            else:
                for (x0,y0),(x1,y1) in zip(train,train[1:]):
                    if x0<x<x1:
                        prediction = y0+(y1-y0)*(x-x0)/(x1-x0)
                        row.update(predicted_directed_d=prediction,signed_error_d=prediction-y,
                                   identity_signed_error_d=x-y,status="evaluated")
                        break
        result["rows"].append(row)
    evaluated = [r for r in result["rows"] if r["status"] == "evaluated"]
    if len(evaluated)<2 or len(evaluated)!=len(hold):
        result["reason"] = "not all independent holdout steps are valid and inside observed support"
        return result
    test_err = [r["signed_error_d"] for r in evaluated]
    identity = [r["identity_signed_error_d"] for r in evaluated]
    rmse = lambda vals: math.sqrt(statistics.mean(v*v for v in vals))
    result.update(max_abs_error_d=max(map(abs,test_err)), rmse_d=rmse(test_err),
                  identity_rmse_d=rmse(identity), status="compared")
    result["passes_engineering_target"] = (result["max_abs_error_d"] <= QA_DENSITY_ERROR and
                                           result["rmse_d"]<result["identity_rmse_d"])
    return result


def analyze(manifest_bytes, roi_bytes):
    s, patches, base = parse_manifest(manifest_bytes)
    records,repeats = parse_roi_rows(roi_bytes,s,patches)
    values = {}
    invalid = 0
    for p in patches:
        for g in GEOMETRIES:
            dark_repeat = statistics.stdev(records[(g,r,p,"dark")]["mean_dn"] for r in repeats)
            for r in repeats:
                row = sample_density(*(records[(g,r,p,role)] for role in ROLES),dark_repeat)
                invalid += row["status"]!="ok"
                values[(p,g,r)] = row
    points = []
    for name,p in patches.items():
        total,net,net_by_repeat = {},{},{}
        for g in GEOMETRIES:
            series = [values[(name,g,r)]["density"] for r in repeats]
            total[g] = density_repeat(series)
            if base is not None and base!=name:
                base_series = [values[(base,g,r)]["density"] for r in repeats]
                net_by_repeat[g] = dict(zip(repeats,[a-b if a is not None and b is not None else None
                                                   for a,b in zip(series,base_series)]))
                net[g] = density_repeat(net_by_repeat[g].values())
        q_total = q_ratio(*(total[g] for g in GEOMETRIES))
        q_net = (q_ratio(*(net[g] for g in GEOMETRIES)) if net else
                 {"value":None,"status":"is_base_fog_control" if base==name else "base_fog_not_measured"})
        points.append({"id":name,"split":p["split"],"region_mm":p["region_mm"],
                       "d_total":total,"d_net":net or None,"q_total":q_total,"q_net":q_net,
                       "repeats":[{"id":r,"d_net":({g:net_by_repeat[g][r] for g in GEOMETRIES} if net else None),
                                   **{g:values[(name,g,r)] for g in GEOMETRIES}} for r in repeats]})
    seen_anomaly = any(any(p[k]["status"].startswith("below_one") for k in ("q_total","q_net")) for p in points)
    return {"schema":"silverlab.callier-result/1","provenance":s["provenance"],
            "scope":"engineering_geometry_pair_only_no_standard_compliance",
            "status":"diagnostic_only" if invalid or seen_anomaly else "observations",
            "invalid_acquisitions":invalid,"anomaly_below_one":seen_anomaly,
            "input_sha256":{"manifest":hashlib.sha256(manifest_bytes).hexdigest(),"roi_csv":hashlib.sha256(roi_bytes).hexdigest()},
            "setup":{"sample":s["sample"],"detector":s["detector"],"geometries":s["geometries"]},
            "base_fog_patch":base,"repeat_ids":repeats,"patches":points,
            "holdout":compare_holdout(points),"traceable_uncertainty":None,
            "notes":["No HP5+ coefficient or phone LUT shipped; declared provenance does not certify an instrument.",
                     "Q_total includes base+fog; Q_net uses measured base+fog separately for the two geometries.",
                     "Repeat SD covers this repeat series only, not traceable uncertainty. T is never clipped to [0,1]."]}


def write_summary(path,result):
    fields = ("patch","split","diffuse_total_d","directed_total_d","diffuse_sd_d","directed_sd_d",
              "diffuse_net_d","directed_net_d","q_total","q_total_status","q_net","q_net_status")
    with path.open("x", encoding="utf8", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(fields)
        for p in result["patches"]:
            def net(g):
                return p["d_net"][g]["mean"] if p["d_net"] else None
            writer.writerow([p["id"],p["split"],*(p["d_total"][g]["mean"] for g in GEOMETRIES),
                             *(p["d_total"][g]["repeat_sd"] for g in GEOMETRIES),
                             *(net(g) for g in GEOMETRIES),p["q_total"]["value"],p["q_total"]["status"],
                             p["q_net"]["value"],p["q_net"]["status"]])


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest", type=Path)
    p.add_argument("roi_csv", type=Path)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--csv", type=Path)
    args = p.parse_args(argv)
    try:
        outs = [x.resolve() for x in (args.out,args.csv) if x is not None]
        require(len(set(outs)) == len(outs) and not any(x.exists() for x in outs),
                "use distinct fresh result paths")
        require(args.out.suffix == ".json" and (args.csv is None or args.csv.suffix == ".csv"),
                "use .json report and optional .csv summary")
        res = analyze(read_bytes(args.manifest,MAX_MANIFEST),read_bytes(args.roi_csv,MAX_CSV))
        with args.out.open("x",encoding="utf8") as f:
            json.dump(res,f,allow_nan=False,indent=2)
            f.write("\n")
        if args.csv:
            write_summary(args.csv,res)
        print(f"{res['provenance']} / {res['status']}: {len(res['patches'])} patches; "
              f"{len(res['repeat_ids'])} placements; holdout {res['holdout']['status']}")
        return 0
    except Rejected as e:
        print(f"Callier rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,ValueError,TypeError,csv.Error,RecursionError):
        print("Callier rejected: invalid manifest, ROI CSV, number or result path",file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
