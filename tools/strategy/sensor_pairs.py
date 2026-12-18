"""Audit SensorLab paired originals before fitting. Does not attest native capture."""
import csv
from pathlib import Path
import math
import sys
from ptc import NativeDng, burst_pair, eq, require


def inspect(folder, roi):
    require((folder/'complete').is_file(), "unfinished series")
    with (folder/'metadata.tsv').open() as f:
        rows = list(csv.DictReader(f, delimiter='\t'))
    require(0 < len(rows) <= 16 and len(rows)%2 == 0, "invalid count")
    require(len(list(folder.glob('*.dng'))) == len(rows), "wrong DNG count")
    timestamps = [int(r["timestamp"]) for r in rows]
    require(all(a < b for a,b in zip(timestamps,timestamps[1:])), "timestamp order")
    for i,r in enumerate(rows):
        require(int(r['frame']) == i, "frame index mismatch")
        for key in ('module','iso','ns','boost','nr','edge','shade','hot','white','cfa'):
            require(r[key] == rows[0][key], "unstable "+key)
        require(r["boost"] == "100" and all(r[k]=="0" for k in ("nr","edge","shade","hot")),
                "unexpected processing")
    seen = set()
    for i in range(0,len(rows),2):
        with NativeDng(folder/f'{i}.dng') as a, NativeDng(folder/f'{i+1}.dng') as b:
            r = rows[i]
            for d in (a,b):
                m = d.metadata
                require(m.iso == int(r["iso"]) and m.exposure_s is not None and
                        eq(m.exposure_s,int(r["ns"])*1e-9), "exposure mismatch")
                require(m.white == int(r["white"]), "white mismatch")
                require(r["cfa"] == "0" and m.sites == ("R","G1","G2","B"), "expected RGGB")
                digest = d.digests()[1]
                require(digest not in seen, "duplicate payload")
                seen.add(digest)
            for site, sample in burst_pair(a,b,roi).items():
                yield [folder.name,i//2,r['module'],m.iso,r['ns'],site,
                       sample['mean_dn'],sample['mean_a_minus_b_dn'],
                       math.sqrt(sample['temporal_variance_dn2']),sample['clip_fraction']]


if __name__ == "__main__":
    out = csv.writer(sys.stdout)
    out.writerow("series pair module iso ns site mean_dn drift_dn rms_dn clipped".split())
    for name in sys.argv[1:]:
        out.writerows(inspect(Path(name),[1792,1280,512,512]))
