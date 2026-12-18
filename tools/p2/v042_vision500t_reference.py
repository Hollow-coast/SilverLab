#!/usr/bin/env python3
"""Read only the SHA-pinned Kodak TI2647C pages; never fit a film model."""
from __future__ import annotations

import argparse
from bisect import bisect_right
import csv
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import statistics
import sys

OLD = {
    "revision": "H-1-5219t July 2015", "sha256": "06eca2287fbaf57a1aeacbb8151bbd48e23aefb30af2114b412e9c1c63f4d1db",
    "bytes": 268020, "page": 4, "page_count": 5, "figure": "TI2647C",
    "url": "https://www.kodak.com/content/products-brochures/Film/VISION3-500T-Color-Negative-Film-7219-TECHNICAL-DATA.pdf#page=4",
}
NEW = {
    "revision": "H-1-5219 March 2026", "sha256": "6d037d8090373ee50d10bedfff3df14777a575dd107c50edcafc7ec5862d0972",
    "bytes": 747860, "page": 3, "page_count": 4, "figure": "TI2647C",
    "url": "https://www.kodak.com/content/products-brochures/motion-picture/KODAK-VISION3-5219-7219-technical-information.pdf#page=3",
}
CHANNELS = "RGB"
# Bounds for reading the DRAWN chart, not errors of the film, process, or instrument.
H_READ = 0.02                  # horizontal chart units, ~0.74 PDF pt
D_READ = 0.015                 # density, ~0.92 PDF pt
LOG10_SIGMA_READ = 0.025       # right vertical axis, ~1.45 PDF pt
INVERSE = (1.5, 4.75)          # shared chart H interval after the low-exposure toe
SIGMA_TICKS = (.100,.050,.040,.030,.020,.010,.009,.008,.007,.006,.005,.004,.003,.002,.001)
UNPRINTED = frozenset((.009,.008,.007))
PARSER = "1.26.5"


class ReferenceError(ValueError):
    pass


def require(ok, message):
    if not ok:
        raise ReferenceError(message)


def open_page(path, revision):
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), "provide a local, regular, pinned source PDF")
    with path.open("rb") as f:
        data = f.read(revision["bytes"] + 1)
    require(len(data) == revision["bytes"] and hashlib.sha256(data).hexdigest() == revision["sha256"],
            f"PDF does not match pinned {revision['revision']}")
    try:
        import pymupdf as pdf
    except ImportError as e:
        raise ReferenceError("install the isolated pinned parser: PyMuPDF==" + PARSER) from e
    require(pdf.VersionBind == PARSER, "wrong PDF parser version for the recorded vector geometry")
    doc = pdf.open(stream=data, filetype="pdf")
    require(doc.page_count == revision["page_count"] and not doc.is_encrypted, "unexpected pages/security")
    page = doc[revision["page"] - 1]
    require(tuple(page.rect) == (0.0,0.0,612.0,792.0) and page.rotation == 0, "unexpected page coordinate system")
    return doc, page


def line(item):
    require(item[0] == "l", "unexpected curve segment; non-line")
    a,b = item[1:]
    require(all(math.isfinite(z) for z in (*a,*b)), "non-finite path coordinate")
    return (a.x,a.y),(b.x,b.y)


def split(items):
    paths = []
    for item in items:
        a,b = line(item)
        if not paths or math.dist(paths[-1][-1],a) > .001:
            paths.append([a])
        paths[-1].append(b)
    return paths


def fit(xs, ys):
    mx,my = statistics.fmean(xs),statistics.fmean(ys)
    den = math.fsum((x-mx)**2 for x in xs)
    require(den > 0, "degenerate axis calibration")
    slope = math.fsum((x-mx)*(y-my) for x,y in zip(xs,ys)) / den
    return my - slope*mx, slope


def axis_map(drawings, words, box):
    left,top,right,bottom = box
    tw,th = right-left,bottom-top
    on_frame=lambda x,k: abs(x-k)<.003
    x_ticks=[]; y_ticks=[]; s_ticks=[]
    for d in drawings:
        if len(d["items"]) != 1:
            continue
        item = d["items"][0]
        if item[0] == "l":
            (x1,y1),(x2,y2)=line(item)
            if left<x1<right and on_frame(x1,x2) and on_frame(max(y1,y2),bottom) and 4<abs(y1-y2)<5:
                x_ticks.append(x1)
            if top<y1<bottom and on_frame(y1,y2) and on_frame(min(x1,x2),left) and 3<abs(x1-x2)<4:
                y_ticks.append(y1)
        elif item[0] == "re":
            a,b,c,e=item[1]
            if on_frame(a,right) and 4<c-a<5 and .4<e-b<.5 and top<b<bottom:
                s_ticks.append((b+e)*.5)
            elif on_frame(a,right) and 4<c-a<5 and .4<e-b<.5 and abs((b+e)*.5-bottom)<.1:
                s_ticks.append((b+e)*.5)
    x_ticks.sort(); y_ticks.sort(reverse=True); s_ticks.sort()
    require((len(x_ticks),len(y_ticks),len(s_ticks)) == (24,14,15), "axis tick count changed")
    x_res=max(abs(y-(left+i*tw/25)) for i,y in enumerate(x_ticks,1))
    d_res=max(abs(y-(bottom-i*th/15)) for i,y in enumerate(y_ticks,1))
    require(x_res < .08 and d_res < .08, "linear plotted H or density axis not confirmed")
    for sigma,yy in zip(SIGMA_TICKS,s_ticks):
        if sigma in UNPRINTED:
            continue
        hits=[w for w in words if right+4<w[0]<right+13 and abs((w[1]+w[3])*.5-yy)<3.1
              and w[4].lstrip("0") == (f"{sigma:g}").lstrip("0")]
        # Literal labels have variable trailing zero (0.10, 0.01, .001).
        if not hits:
            hits=[w for w in words if right+4<w[0]<right+13 and abs((w[1]+w[3])*.5-yy)<3.1
                  and w[4].replace(".","",1).isdigit() and float(w[4])==sigma]
        require(len(hits)==1, f"unverified drawn sigma label at {sigma}")
    paired=[(math.log10(s),y) for s,y in zip(SIGMA_TICKS,s_ticks) if s not in UNPRINTED]
    a,b=fit(*zip(*paired))
    s_res=max(abs(y-(a+b*math.log10(s))) for s,y in zip(SIGMA_TICKS,s_ticks))
    require(-58 < b < -57.6 and s_res < .1, "the right Sigma D axis is not the pinned logarithmic scale")
    return (a,b),{"frame_pdf_points":box,"minor_ticks_x":24,"minor_ticks_D":14,"sigma_ticks":15,
                  "sigma_labeled_ticks":len(paired),"max_tick_residual_pt":{"H":x_res,"D":d_res,"sigma":s_res},
                  "y_intercept_pt_for_log10_sigma":a,"y_pt_per_decade":b,
                  "axis_formula":{"H":"5*(x-left)/(right-left)","D":"3*(bottom-y)/(bottom-top)",
                                  "log10_sigma_D":"(y-intercept)/pt_per_decade"}}


@dataclass(frozen=True)
class Curve:
    hs: tuple
    ys: tuple

    def __post_init__(self):
        require(len(self.hs)==len(self.ys) and len(self.hs)>=2 and self.hs[0]==0 and self.hs[-1]==5,
                "curve must span the exact TI2647C plotted H domain")
        require(all(math.isfinite(x) for x in (*self.hs,*self.ys)), "non-finite curve")
        require(all(a<b for a,b in zip(self.hs,self.hs[1:])), "ambiguous or reversed path")

    def at(self,x):
        require(math.isfinite(x) and self.hs[0]<=x<=self.hs[-1], "H would extrapolate the source curve")
        i=bisect_right(self.hs,x)-1
        if i==len(self.hs)-1 or self.hs[i]==x:
            return self.ys[i]
        t=(x-self.hs[i])/(self.hs[i+1]-self.hs[i])
        return self.ys[i]+t*(self.ys[i+1]-self.ys[i])

    def points(self,lo,hi):
        require(lo<=hi, "invalid interpolation bracket")
        return [(lo,self.at(lo))]+[(h,y) for h,y in zip(self.hs,self.ys) if lo<h<hi]+[(hi,self.at(hi))]

    def extrema(self,lo,hi):
        ys=[y for _,y in self.points(lo,hi)]
        return min(ys),max(ys)

    def verify_inverse(self):
        points=self.points(*INVERSE)
        require(all(a[1]<b[1] for a,b in zip(points,points[1:])), "density is not strictly monotone on shared inverse interval")
        return points

    def invert(self,D):
        points=self.verify_inverse()
        y=[p[1] for p in points]
        require(math.isfinite(D) and y[0]<=D<=y[-1], "density outside shared monotone H interval for that channel")
        k=bisect_right(y,D)-1
        if y[k]==D or k==len(y)-1:
            return points[k][0]
        h,v=points[k]; hn,vn=points[k+1]
        return h+(D-v)*(hn-h)/(vn-v)


@dataclass
class Reference:
    drawings: dict
    provenance: dict

    def evaluate(self,channel,h=None,density=None):
        require(channel in CHANNELS and len(channel)==1, "choose one Kodak measurement channel R/G/B")
        require((h is None)!=(density is None), "choose exactly one input: plotted H or channel density")
        D,S=(self.drawings[t,channel] for t in ("density","grain"))
        query="log_relative_exposure_plot"; edge_uncertainty=False
        if density is not None:
            query="absolute_density"
            require(math.isfinite(density), "non-finite channel density")
            h=D.invert(density)
            lo=D.invert(density-D_READ)-H_READ
            hi=D.invert(density+D_READ)+H_READ
            require(INVERSE[0]<=lo<=hi<=INVERSE[1], "density uncertainty would leave the verified monotone H interval")
        else:
            require(math.isfinite(h) and 0<=h<=5, "H outside plotted [0,5]; no extrapolation")
            lo=max(0.,h-H_READ); hi=min(5.,h+H_READ)
            edge_uncertainty=h-H_READ<0. or h+H_READ>5.
        Dlo,Dhi=D.extrema(lo,hi)
        slo,shi=S.extrema(lo,hi)
        # Interpolate in the native plotted LOG ordinate, never in sigma_D or RMS.
        st=10**S.at(h)
        sb=[10**(slo-LOG10_SIGMA_READ),10**(shi+LOG10_SIGMA_READ)]
        return dict(channel=channel,input_kind=query,log_relative_exposure_plot=h,
                    H_read_range=[lo,hi],H_read_range_clipped_to_chart=edge_uncertainty,
                    D_absolute=D.at(h),D_read_range=[Dlo-D_READ,Dhi+D_READ],
                    sigma_D=st,sigma_D_read_range=sb,rms_1000sigma_D=1000*st,
                    rms_read_range=[1000*x for x in sb],
                    revision=OLD["revision"],page=OLD["page"],figure=OLD["figure"],source_sha256=OLD["sha256"])


def extract(path):
    doc,p=open_page(path,OLD)
    try:
        drawings=p.get_drawings()
        words=p.get_text("words")
        require(not p.get_images(),"2015 TI2647C was expected to be vector, not a raster redraw")
        text=p.get_text()
        require(all(t in text for t in ("TI2647C","Diffuse rms Granularity Curves","48-micrometer aperture",
                    "Blue Density","Green Density","Red Density","Blue Grain","Green Grain","Red Grain",
                    "LOG RELATIVE EXPOSURE","GRANULARITY SIGMA D","Process: ECN-2")), "TI2647C captions/legend not found")
        frames=[]
        for d in drawings:
            if len(d["items"])==1 and d["items"][0][0]=="re":
                x,y,r,b=d["rect"]
                if 60<x<75 and 150<y<175 and 245<r<255 and 335<b<355 and d["type"]=="s":
                    frames.append((x,y,r,b))
        require(len(frames)==1,"TI2647C exact unique boxed axes missing")
        box=frames[0]
        (left,top,right,bottom)=box
        (a,b),axes=axis_map(drawings,words,box)
        kinds={"density":[],"grain":[]}
        for d in drawings:
            x,y,r,bot=d["rect"]
            if abs(x-left)>.003 or abs(r-right)>.003 or y<top or bot>bottom or len(d["items"])<20:
                continue
            require(d["type"]=="s" and .9<=d["width"]<=1.05, "unknown curve stroke")
            dash=d["dashes"]
            require(dash in ("[] 0","[ 1.8001 1.8001 ] 0"), "unknown curve dash family")
            kind="density" if dash=="[] 0" else "grain"
            for k,sub in enumerate(split(d["items"])):
                hs=tuple(5*(x-left)/(right-left) for x,_ in sub)
                ys=tuple(y for _,y in sub)
                raw=Curve(hs,ys)
                require(len(sub)>60,"unexpected short/disconnected curve")
                kinds[kind].append((raw,d["seqno"],k))
        require(all(len(kinds[t])==3 for t in kinds), "six independent full-length traces not found")
        output={}; label_receipts={}
        for kind,paths in kinds.items():
            compatible=[w for w in words if len(w[4])==1 and w[4] in CHANNELS and left+100<w[0]<right
                        and (top<w[1]<top+80 if kind=="density" else top+95<w[1]<bottom)]
            require(len(compatible)==3 and {w[4] for w in compatible}==set(CHANNELS), "missing distinct inline channel labels")
            seen=set()
            for w in compatible:
                x,y=(w[0]+w[2])/2,(w[1]+w[3])/2
                h=5*(x-left)/(right-left)
                ranked=sorted((abs(cur.at(h)-y),i) for i,(cur,*_) in enumerate(paths))
                gap=ranked[1][0]-ranked[0][0]
                delta,index=ranked[0]
                require(index not in seen and delta<10 and gap>3, "ambiguous channel label; no color sorting fallback")
                seen.add(index)
                raw,seq,k=paths[index]
                c=w[4]
                fy=(lambda y:3*(bottom-y)/(bottom-top)) if kind=="density" else (lambda y:(y-a)/b)
                mapped=Curve(raw.hs,tuple(fy(z) for z in raw.ys))
                if kind=="density": mapped.verify_inverse()
                output[kind,c]=mapped
                label_receipts[kind+"_"+c]=dict(stroke_seq=seq,subpath=k,vertices=len(raw.hs),
                                                label_offset_pt=delta,runner_up_gap_pt=gap)
        domains={c:[output["density",c].at(i) for i in INVERSE] for c in CHANNELS}
        slopes={}
        for c in CHANNELS:
            uv=output["density",c].verify_inverse()
            slopes[c]=min((bn-an)/(bh-ah) for (ah,an),(bh,bn) in zip(uv,uv[1:]))
        require(min(slopes.values())>.15, "density inverse interval too ill-conditioned for publication")
        receipt=dict(schema="silverlab.vision500t-d1.v1",source=OLD,process="ECN-2",
                     aperture_um=48,method="diffuse RMS, RGB microdensitometer, source modified measurement technique",
                     axes=axes,curves=label_receipts,lookups=dict(H_plot=[0,5],shared_monotone_H_before_read_margin=INVERSE,
                         absolute_D_by_channel_before_read_margin=domains,
                         minimum_density_slope_D_per_chart_H=slopes,
                         common_absolute_D_intersection_before_read_margin=[max(x[0] for x in domains.values()),
                                                                            min(x[1] for x in domains.values())],
                         no_extrapolation=True,no_camera_stops_or_EV_conversion=True),
                     reading_padding=dict(H_plot=H_READ,D=D_READ,log10_sigma=LOG10_SIGMA_READ,
                                          not_instrument_or_roll_uncertainty=True),
                     parser="PyMuPDF "+PARSER)
        return Reference(output,receipt)
    finally:
        doc.close()


def audit_new(path):
    doc,p=open_page(path,NEW)
    try:
        text=p.get_text()
        require("48-micrometre aperture" in text and "different equipment" in text, "missing revised surrounding captions")
        substrate=doc[0].get_text()
        require("Anti-halation" in substrate and "replaces the traditional remjet" in substrate,
                "source revision text changed")
        candidates=[x for x in p.get_image_info(xrefs=True) if x["width"]==587 and x["height"]==574 and x["xref"]==8]
        require(len(candidates)==1,"expected one separate raster TI2647C panel")
        raster=candidates[0]
        return dict(source=NEW,chart_representation="embedded monochrome chart raster (DeviceRGB storage)",
                    chart_xref=8,pixel_size=[raster["width"],raster["height"]],page_box=raster["bbox"],
                    raster_pixel_digest_md5=raster["digest"].hex(),
                    numeric_lookup_used=False,revised_undercoat_notice=True,
                    qualification="later raster witness of TI2647C, no statistically independent granularity measurement established")
    finally:
        doc.close()


def export(ref,target):
    # A fresh directory is required; do not overwrite existing derived evidence.
    dest=Path(target)
    dest.mkdir(mode=0o700,parents=False,exist_ok=False)
    keys=("channel","log_relative_exposure_plot","D_absolute","D_read_lo","D_read_hi",
          "sigma_D","sigma_D_read_lo","sigma_D_read_hi","rms_1000sigma_D","rms_read_lo","rms_read_hi",
          "source_sha256","page","figure","H_read_range_clipped_to_chart")
    data=[]
    for i in range(51):
        for c in CHANNELS:
            ans=ref.evaluate(c,h=i/10)
            r=dict(ans)
            for k,field in (("D","D_read_range"),("sigma_D","sigma_D_read_range"),("rms","rms_read_range")):
                r[k+"_read_lo"],r[k+"_read_hi"]=ans[field]
            data.append({k:format(r[k],".8g") if isinstance(r[k],float) else r[k] for k in keys})
    table=dest/"TI2647C-2015-plot-samples.csv"
    with table.open("x",encoding="utf-8",newline="") as stream:
        writer=csv.DictWriter(stream,fieldnames=keys,lineterminator="\n")
        writer.writeheader()
        writer.writerows(data)
    details=dict(ref.provenance,table=dict(path=table.name,rows=len(data),step_plot_H=.1,
                  sha256=hashlib.sha256(table.read_bytes()).hexdigest(),
                  meaning="sampled rendering of the published chart; interpolator uses the pinned vectors, not this grid"))
    with (dest/"provenance.json").open("x",encoding="utf-8") as f:
        json.dump(details,f,ensure_ascii=False,indent=2,allow_nan=False)
        f.write("\n")
    return details


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pdf",required=True,type=Path,help="local SHA-pinned Kodak source, not a network request")
    commands=parser.add_subparsers(dest="command",required=True)
    q=commands.add_parser("lookup")
    q.add_argument("--channel",required=True,choices=tuple(CHANNELS))
    x=q.add_mutually_exclusive_group(required=True)
    x.add_argument("--logh",type=float)
    x.add_argument("--density",type=float)
    e=commands.add_parser("export")
    e.add_argument("--new-directory",required=True,type=Path)
    commands.add_parser("audit-2026")
    args=parser.parse_args()
    try:
        if args.command=="audit-2026":
            payload=audit_new(args.pdf)
        else:
            ref=extract(args.pdf)
            payload=(ref.evaluate(args.channel,h=args.logh,density=args.density) if args.command=="lookup"
                     else export(ref,args.new_directory))
        print(json.dumps(payload,ensure_ascii=False,indent=2,allow_nan=False))
    except (OSError,ValueError) as e:
        print("D1 REFUSED: "+str(e),file=sys.stderr)
        return 2
    return 0


if __name__=="__main__":
    sys.exit(main())
