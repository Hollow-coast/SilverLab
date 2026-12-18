#!/usr/bin/env python3
"""Isolated Android v0.42 trace preparer and bit-exact comparator; no device actions."""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import shutil
import stat
import struct
import subprocess
import sys

W, H = 4656, 3496
PUBLIC_RAW_SHA = "14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d"
CONTROLS = {
    (12,15), (12,3480), (4643,15), (4643,3480), (2330,1748),
    (512,511), (512,512), (512,513),
    (17,449), (17,450), (17,3149), (17,3150), (17,3151),
}
STAGES = {"norm", "input", "half", "gles-raw", "gles-q", "gles-coordinate", "vk-raw", "vk-q"}
CORE_SHADERS = (
    "app/src/main/cpp/shaders/ultra_grain_dir.comp",
    "app/src/main/resources/silverlab/grain.glsl",
    "app/src/main/java/com/silverlab/film/engine/FilmShaders.kt",
)
PATCH_BASE = {
    'tools/p1/Probe.kt': '4788964b387f3d90ce19409b7168903c12dd50cb64a809052861f07de13324a2',
    'app/src/main/java/com/silverlab/film/engine/FilmGpuEngine.kt': 'ef5e32b346e70ea622abd4cdbc5e981cdbe16e007f651957bd8c282de59af388',
    'app/src/main/java/com/silverlab/film/engine/FilmShaders.kt': 'edba9db136231e963777e57946337f8dbdecfdc9e8875c267fcf79256ecf4665',
    'app/src/main/java/com/silverlab/film/engine/VulkanComputeBridge.kt': '9641bcee608088bb937016a4db7fcb70e735689c7d6a760d191e49c929577cfb',
    'app/src/main/cpp/shaders/ultra_grain_dir.comp': '906a2a569683cac652ef5d1e680dac9acd9c95ebcf75f0b5985df20bb1e89ddc',
    'app/src/main/cpp/vulkan_jni.cpp': 'baabd8189f0a56b9fe4aff2d351d9f7274ad756bba42ac8bb31cb6ea7899306a',
}
CLONE = (
    "gradlew", "gradle", "gradle.properties", "build.gradle.kts", "settings.gradle.kts",
    "app/build.gradle.kts", "app/proguard-rules.pro", "app/src/main",
    "tools/p1/AndroidManifest.xml", "tools/p1/Probe.kt", "tools/p2/Aperture.kt", "tools/p2/RawExport.kt",
)


def need(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    checksum = hashlib.sha256()
    with Path(path).open("rb") as f:
        for chunk in iter(lambda: f.read(1024*1024), b""):
            checksum.update(chunk)
    return checksum.hexdigest()


def command(argv, cwd):
    return subprocess.check_output(argv, cwd=cwd)


def validate_destination(root, dst):
    raw = Path(dst)
    need(raw.is_absolute(), "use an explicit absolute scratch directory")
    need(not raw.exists() and not raw.is_symlink(), "scratch must not exist")
    dst = raw.resolve()
    need(dst.parent.is_dir(), "scratch parent must exist")
    need(root != dst and root not in dst.parents, "scratch cannot be within the original checkout")
    return dst


def prepare(root, new_dir, mode):
    dst = validate_destination(root, new_dir)
    project = Path(command(["git", "rev-parse", "--show-toplevel"], root).decode().strip()).resolve()
    need(project == root, "run from the checked-out project")
    # Never carry a dirty Android source tree, external files, local config or ignored _devlog.
    subprocess.run(["git", "diff", "--quiet", "HEAD", "--", *CLONE], cwd=root, check=True)
    file_data = command(["git", "ls-files", "-z", "--", *CLONE], root)
    originals = [Path(p.decode()) for p in file_data.split(b"\0") if p]
    need(bool(originals), "no tracked Android sources")
    for p in originals:
        need(not p.is_absolute() and ".." not in p.parts, f"invalid tracked path {p}")
        using = root / p
        need(stat.S_ISREG(using.lstat().st_mode) and using.resolve() == using, f"nonregular tracked path {p}")
    for path, digest in PATCH_BASE.items():
        need(sha(root/path)==digest, f"v0.42 probe baseline changed: {path}")
    dst.mkdir(mode=0o700)
    for p in originals:
        target = dst / p
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(root / p, target)
    java = dst / "app/src/main/java/com/silverlab/film"
    for p in ("tools/p1/Probe.kt", "tools/p2/Aperture.kt", "tools/p2/RawExport.kt"):
        shutil.copy2(dst / p, java / Path(p).name)
    shutil.copy2(dst / "tools/p1/AndroidManifest.xml", dst / "app/src/main")
    patch = Path(__file__).with_name({"trace":"v042_gpu_trace.patch","rgb-control":"v042_gpu_rgb_control.patch"}[mode])
    subprocess.run(["git", "apply", "--check", "--unidiff-zero", str(patch)], cwd=dst, check=True)
    subprocess.run(["git", "apply", "--unidiff-zero", str(patch)], cwd=dst, check=True)
    # No normal application build may accidentally override the installed primary package.
    gradle = dst / "app/build.gradle.kts"
    content = gradle.read_text()
    anchor = '        applicationId = if (deviceTest) "com.silverlab.film.test042" else "com.silverlab.film"'
    need(content.count(anchor) == 1, "unexpected QA applicationId template")
    line = '        check(deviceTest) { "v0.42 GPU QA requires -PsilverlabDeviceTest=true" }'
    gradle.write_text(content.replace(anchor, line + "\n" + anchor))
    probe = java / "Probe.kt"
    content = probe.read_text()
    anchor = "  super.onCreate(state)"
    need(content.count(anchor) == 1, "unexpected Probe")
    launch = "parity" if mode == "trace" else "sparse-rgb"
    launch_guard = f'''
  check(packageName=="com.silverlab.film.test042")
  check(intent.getBooleanExtra("{launch}",false))
'''
    body = '    FilmProfileRepository.init(applicationContext)'
    need(content.count(body)==1, "unexpected Probe setup")
    # Verify the exact public file within the app as well as in host setup.
    generated = '"trace.csv"' if mode=="trace" else '"sample-gles.csv","sample-vulkan.csv"'
    validation = f'''    for (name in listOf({generated})) {{
        val old=File(filesDir,name)
        check(!old.exists() || old.delete()) {{ "could not clear stale diagnostic result: "+name }}
    }}
    val digest=java.security.MessageDigest.getInstance("SHA-256")
    File(filesDir,"full.dng").inputStream().use {{ file ->
        val buffer=ByteArray(65536)
        while(true) {{ val n=file.read(buffer); if(n<0)break; digest.update(buffer,0,n) }}
    }}
    check(digest.digest().joinToString(""){{"%02x".format(it)}}=="{PUBLIC_RAW_SHA}") {{ "QA requires the pinned public CC0 DNG" }}
'''
    probe.write_text(content.replace(anchor,anchor+launch_guard).replace(body,validation+body))
    # No debug SensorLab sources/manifest, and no camera permission in this application.
    need(not (dst/"app/src/debug").exists(), "unexpected debug entry point")
    manifest = (dst/"app/src/main/AndroidManifest.xml").read_text()
    need("CAMERA" not in manifest and "SensorLab" not in manifest, "unexpected diagnostic manifest")
    if mode == "rgb-control":
        for path in CORE_SHADERS:
            need(sha(root/path) == sha(dst/path), f"control shader changed: {path}")
    receipt = dict(
        head=command(["git","rev-parse","HEAD"],root).decode().strip(), mode=mode,
        required_package="com.silverlab.film.test042", patch_sha256=sha(patch),
        shader_sha256={path:sha(dst/path) for path in CORE_SHADERS},
    )
    (dst/"v042-provenance.json").write_text(json.dumps(receipt,sort_keys=True,indent=2)+"\n")
    print(dst)


def verify_raw(path):
    need(sha(path)==PUBLIC_RAW_SHA, "only the documented public CC0 DNG #4128 is accepted")
    print(PUBLIC_RAW_SHA)


def coordinates(x,y):
    need(0<=x<W and 0<=y<H, f"invalid native raster coordinate {x},{y}")
    return x,y


def make_points(archive_csv, output):
    seen=set()
    with archive_csv.open(newline="") as f:
        for row in csv.DictReader(f):
            point=coordinates(int(row["x"]),int(row["y"]))
            need(point not in seen, "duplicate historical coordinate")
            seen.add(point)
    need(len(seen)==111, "expected 111 archived grain coordinates")
    with output.open("x", newline="") as f:
        csv.writer(f).writerows(sorted(seen|CONTROLS, key=lambda p:(p[1],p[0])))


def from_bits(bits):
    return struct.unpack("<f",struct.pack("<I",bits))[0]


def f32(value):
    return struct.unpack("<f",struct.pack("<f",value))[0]


def hex_word(value):
    need(re.fullmatch(r"[a-fA-F0-9]{8}",value) is not None, "malformed Float32 bit word")
    return int(value,16)


def trace_rows(path):
    rows={}
    with path.open(newline="") as f:
        reader=csv.DictReader(f)
        need(reader.fieldnames==["x","yTop","yGL","stage","channel","bits"], "trace column names")
        for r in reader:
            x,y,g,c=(int(r[k]) for k in ("x","yTop","yGL","channel"))
            coordinates(x,y)
            need(g==y, "offscreen export maps logical top row to FBO row zero")
            need(c in (0,1,2), "unknown channel")
            fields=rows.setdefault((x,y,c),{})
            stage=r["stage"]
            need(stage in STAGES and stage not in fields, "unknown or repeated stage")
            fields[stage]=hex_word(r["bits"])
    need(bool(rows), "trace must not be empty")
    points={(x,y) for x,y,_ in rows}
    need(len(rows)==3*len(points) and all(set(a)==STAGES for a in rows.values()),"trace is incomplete")
    return rows


def rgb_rows(path):
    out={}
    with path.open(newline="") as f:
        reader=csv.DictReader(f)
        need(reader.fieldnames==["x","yTop","yGL","r","g","b","vkQR","vkQG","vkQB"],"RGB16 column names")
        for r in reader:
            x,y,g=(int(r[k]) for k in ("x","yTop","yGL"))
            coordinates(x,y)
            need(g==y and (x,y) not in out,"inconsistent or repeated RGB16 coordinate")
            pixels=tuple(int(r[c]) for c in "rgb")
            need(all(0<=v<=65535 for v in pixels),"not RGB16")
            out[x,y]=(pixels,tuple(hex_word(r[k]) for k in ("vkQR","vkQG","vkQB")))
    return out


def compare(trace_path, gles_path=None, vulkan_path=None):
    rows=trace_rows(trace_path)
    stats=dict(input_half=0, input_round=0, raw_bits=0, raw_values=0, residual_bits=0,
               residual_values=0, gles_round=0, vk_round=0, rgb16_pixels=None, untouched_vk_residual_bits=None)
    ranks={"raw":0.0,"residual":0.0}
    nonzero={"raw":0,"residual":0}
    points={(x,y) for x,y,_ in rows}
    witnesses={}
    for (x,y,c),m in sorted(rows.items()):
        q={k:from_bits(v) for k,v in m.items()}
        need(all(math.isfinite(v) for v in q.values()),"nonfinite shader value")
        need(q["gles-coordinate"]==(x+.5,y+.5,1.0)[c],"actual GLSL coordinate sentinel disagrees")
        stats["input_half"]+=m["input"]!=m["half"]
        stats["input_round"]+=q["input"]!=math.floor(f32(f32(q["norm"]*2048)+.5))/2048
        for kind,g,v in (("raw","gles-raw","vk-raw"),("residual","gles-q","vk-q")):
            stats[kind+"_bits"]+=m[g]!=m[v]
            stats[kind+"_values"]+=q[g]!=q[v]
            delta=abs(q[g]-q[v])
            ranks[kind]=max(ranks[kind],delta)
            nonzero[kind]+=q[g]!=0 or q[v]!=0
            if m[g]!=m[v]:
                witnesses.setdefault(kind,{"x":x,"y":y,"channel":c,"gles_bits":f"{m[g]:08x}","vk_bits":f"{m[v]:08x}"})
        for kind,pre,post in (("gles","gles-raw","gles-q"),("vk","vk-raw","vk-q")):
            stats[kind+"_round"]+=q[post]!=math.floor(f32(f32(q[pre]*4096)+.5))/4096
    need(nonzero["raw"]>0 and nonzero["residual"]>0,"all-zero render is not valid evidence")
    if gles_path:
        need(vulkan_path is not None,"pass both RGB16 controls")
        gles,vk=rgb_rows(gles_path),rgb_rows(vulkan_path)
        need(set(gles)==set(vk)==points,"RGB16 and trace must cover the same coordinates")
        need(any(any(v[0]) for v in gles.values()) and any(any(v[0]) for v in vk.values()),"all-zero RGB16 readback")
        stats["rgb16_pixels"]=sum(gles[p][0]!=vk[p][0] for p in points)
        stats["untouched_vk_residual_bits"]=sum(
            vk[x,y][1][c]!=m["vk-q"] for (x,y,c),m in rows.items())
    else:
        need(vulkan_path is None,"pass both RGB16 controls")
    return dict(points=len(points), channels=len(rows), observed_differences=stats,
                maximum_delta=ranks, nonzero=nonzero, first_witness=witnesses)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    sub=parser.add_subparsers(dest="action",required=True)
    prep=sub.add_parser("prepare")
    prep.add_argument("mode",choices=("trace","rgb-control"))
    prep.add_argument("scratch",type=Path)
    raw=sub.add_parser("verify-input")
    raw.add_argument("public_raw",type=Path)
    targets=sub.add_parser("points")
    targets.add_argument("historical_csv",type=Path); targets.add_argument("output",type=Path)
    check=sub.add_parser("compare")
    check.add_argument("trace_csv",type=Path)
    check.add_argument("--gles-rgb16",type=Path);check.add_argument("--vulkan-rgb16",type=Path)
    args=parser.parse_args()
    if args.action=="prepare":
        prepare(Path(__file__).resolve().parents[2],args.scratch,args.mode)
    elif args.action=="verify-input":
        verify_raw(args.public_raw)
    elif args.action=="points":
        make_points(args.historical_csv,args.output)
    else:
        print(json.dumps(compare(args.trace_csv,args.gles_rgb16,args.vulkan_rgb16),sort_keys=True,indent=2))


if __name__=="__main__":
    try:
        main()
    except (ValueError,OSError,KeyError,subprocess.CalledProcessError) as error:
        sys.exit(f"v0.42 parity: {error}")
