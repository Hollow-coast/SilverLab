#!/usr/bin/env python3
"""Emit TSV for Swift/Kotlin test-only numerical parity probes from validated synthetic cases."""
import json

from spectral_scan import CHANNELS, analyze
from spectral_scan_fixture import fixture


def values(v):
    return ",".join(str(x) for x in v)


def run():
    for step in (1,2):
        for per_energy in (False,True):
            for neutral in (False,True):
                s=fixture(step)
                w=s["wavelength_nm"]
                if neutral:
                    s["negative"].update(density=[.37]*len(w),base_fog={"kind":"absent"})
                receiver=s["receivers"][0]
                if per_energy:
                    receiver["unit"]="relative_response_per_energy"
                    for c in CHANNELS:
                        v=receiver["channels"][c]["values"]
                        receiver["channels"][c]["values"]=[r*q/550. for r,q in zip(v,w)]
                result=analyze(json.dumps(s).encode())
                rows={c["id"]:c for c in result["captures"]}
                for light in s["illuminants"]:
                    for channel in CHANNELS:
                        v=rows[light["id"]]["channels"][channel]
                        fields=[f"{light['id']}-{channel}-{step}nm-{per_energy}-{neutral}",
                                light["unit"],receiver["unit"],
                                values(w),values(s["negative"]["density"]),values(light["values"]),
                                values(receiver["channels"][channel]["values"]),
                                str(v["transmission_over_clear"]),str(v["density_scan"])]
                        print("\t".join(fields))


if __name__=="__main__":
    run()
