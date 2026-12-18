"""Plan a fixed-shutter series before acquisition. Never attest native capture."""
import argparse
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import ptc


def plan(module, mode, gain, iso, seconds, roi, repeats):
    if not 1 <= repeats <= ptc.MAX_PAIRS // 9:
        raise ValueError("Invalid repeat count")
    pairs = []
    for index in range(9):
        level = "dark" if index == 0 else f"flat-{index:02}"
        kind = "dark" if index == 0 else "holdout" if index in (3, 6) else "train"
        for repeat in range(1, repeats + 1):
            pairs.append(dict(kind=kind, level=level, exposure_seconds=seconds,
                              files=[f"captures/{level}-{repeat:02}-{side}.dng" for side in "AB"]))
    draft = dict(schema=ptc.SCHEMA, dataset_kind="native", module=module, mode=mode,
                 gain_token=gain, iso=iso, roi=roi, pairs=pairs)
    # Validate all structural fields without creating an operator attestation.
    with TemporaryDirectory() as tmp:
        path = Path(tmp) / "structure.json"
        path.write_text(json.dumps(dict(draft, dataset_kind="synthetic")))
        ptc.manifest(path)
    return draft


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dest", type=Path)
    for name in ("module", "mode", "gain"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--iso", type=int, required=True)
    parser.add_argument("--seconds", type=float, required=True)
    parser.add_argument("--roi", nargs=4, type=int, required=True)
    parser.add_argument("--repeats", type=int, default=1)
    args = vars(parser.parse_args())
    dest = args.pop("dest")
    draft = plan(**args)
    dest.mkdir(parents=True, exist_ok=False)
    (dest / "captures").mkdir()
    (dest / "draft.json").write_text(json.dumps(draft, indent=2) + "\n")
