# Android v0.42 B1: Vulkan colour-master baseline

This is an isolated **measurement**, not a change to the production renderer
or a claim about a handset. It runs the shipping Android
`FilmGpuEngine.develop(...output16Bit=true)` + `HiBitExportSink(PNG16)` from
`3192a00958eff368d26b81dd75db9f3dbe039834`. The app activity is a camera-free
Debug QA entry point; no UI timing, gallery operation, iOS or phone is part of
these numbers. No device input other than public CC0 DNG #4128 is accepted;
both host preparation and the app require its SHA-256
`14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d`.
The original is 4656×3496 Bayer. No image or APK is bundled with this tool.

## What runs

Portra 400 → Endura Premier (LUT), 81-band optics in the print branch,
16 rays, PHYSICAL grain, full 35mm gate, PNG16 RGB master. Choose one ordinary
profile per fresh process; Raw DNG is verified, decoded once and then reused
for warm renders. Standard GLES handles Bayer upload/development, 81-band
integration/C2, optics, and final RGB packing for both cases. In the Vulkan
case the data crosses a GLES density target and strip-wise native Vulkan
grain compute before returning to GLES, rather than a full Vulkan port.
The ordinary route still runs legacy separable halation: experimental Vulkan
FFT is **not invoked**. It has no valid sample (not zero cost). The existing
`lastFftMs` or `lastGrainDirMs` metrics are Android CPU/JNI wall times,
not Vulkan timestamps.

- Host elapsed stages use monotonic clocks. GLES enqueue times are not GPU
  execution times. A read or existing `glFinish` can include earlier queued
  work; the GLES final bucket includes its inline grain, 81-band optics and
  normal synchronization (no granular GLES timestamp). No artificial
  `glFinish`, `glGetError`, extra readback or wait is introduced.
- Vulkan native allocations, map/copy in and out, command/descriptor/UBO setup,
  submit, completion fence wait, cleanup, and profiling query CPU time are
  separately reported within the JNI wall bucket. Three VkDeviceMemory
  allocations per strip (in/out/UBO), not reused; Kotlin two direct buffers
  are shared between the strips in one render, not across renders. Raw frame
  and linear FBO cache are reused in subsequent same-frame runs. Logical
  texture sizes and total requested memory allocations are not resident
  memory or bandwidth measurements. One existing raw decoder loads the file
  before Bayer provenance, therefore verify and decode are rounded only in
  the report, not modeled as zero.
- Vulkan top/bottom queue stamps surround only that strip dispatch, not
  whole render or pre/post copies. The same chosen queue must have
  timestampValidBits and a positive timestampPeriod; details in the
  [Khronos timing guide](https://docs.vulkan.org/samples/latest/samples/api/timestamp_queries/README.html).
  Query results are read after the **existing** fence without a new wait.
  Wrap is masked with the queue bitwidth; a duration with an ambiguous
  wrap or not-ready query is omitted. Query/CPU fence intervals overlap;
  never add them. On the recorded AVD, Vulkan timestamps came from
  **SwiftShader**, a software device. They are actual driver-reported queue
  elapsed time, not evidence about physical GPU cycles.
- `png_sink_rows_wall` measures RGB16 filter staging + compression + temp
  writes (not just CPU deflate); `pngFinishNs` is final deflater flush,
  metadata/IDAT copy and the outer file write. RGB16 packing/ARGB preview
  conversion and GL read are separate. No per-pixel checksum is inserted in
  the measured strip loop. The app hashes the finished file after timing.
- VmRSS/VmHWM (KiB) are the Android guest process, sampled between renders
  outside the pipeline clocks, with native heap observed separately. VmHWM
  is process lifetime, not per-phase, a Java peak, physical driver memory,
  or Mac-host memory. No repeated PSS polling. See [Android memory concepts](https://developer.android.com/topic/performance/memory/guide/concepts).
- Read-only observation for future QA: `submitAndWait` returns false for
  both submit errors and wait failure. B1 never reproduced a timeout and
  doesn't change the underlying timeout or freeing contract. A failed
  instrumented dispatch emits no success data.

## Reproduction (one disposable AVD only)

Use JDK17, local Android SDK and Gradle wrapper. Builds leave the source
checkout unchanged. `prepare` requires a new path outside it from the pinned
commit, copies only tracked Android assets/source, patches only the separate
profile copy and refuses missing `-PsilverlabDeviceTest=true` when building.

    tool=tools/p2/v042_b1.py
    out=$(mktemp -d)
    python3 -B "$tool" prepare control "$out/control"
    python3 -B "$tool" prepare profile "$out/profile"
    python3 -B "$tool" prepare warm-control "$out/warm-control" # optional
    (cd "$out/control" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true)
    (cd "$out/profile" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true)
    (cd "$out/warm-control" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true) # optional

Give every ADB invocation an explicit disposable emulator serial; check
`ro.kernel.qemu=1`, test042 Debug `aapt dump badging` and absence of CAMERA
permission. Install corresponding APK. Verify the SHA locally, then load only
that CC0 public DNG into the QA package's own sandbox (one copy is enough):

    pkg=com.silverlab.film.test042
    sha=14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d
    test "$(shasum -a 256 "$raw" | awk '{print $1}')" = "$sha"
    adb -s "$serial" shell run-as "$pkg" mkdir -p files
    adb -s "$serial" shell -T run-as "$pkg" tee files/full.dng < "$raw" >/dev/null

Use a fresh PID, mode and exact run ID, such as `B1-pvk1024` (profile, Vulkan).
Prefixes `c p w` correspond respectively to control, profile, optional
warm-control builds. Use backend `vk` or `gles`, and cap 1024 or 2048
(`w` only 1024). Example:

    run=B1-pvk1024
    mkdir -p "$out/captures/$run"
    adb -s "$serial" shell am start -S -n "$pkg/com.silverlab.film.Probe" --es b1-run "$run" --es b1-backend vk --ei b1-cap 1024
    pid=$(adb -s "$serial" shell pidof "$pkg" | tr -d '\r')
    printf '%s\n' "$pid" > "$out/captures/$run/pid.txt"
    adb -s "$serial" logcat -d --pid="$pid" -s B1Probe:I B1Kotlin:I B1Native:I SilverLabVK:I AndroidRuntime:E > "$out/captures/$run/run.log"
    # Poll the previous log command until a fresh "B1_DONE run=$run";
    # an absent marker, stale directory/PID, wrong actual backend or failure is not acceptance.
    adb -s "$serial" exec-out run-as "$pkg" cat "files/$run/frame.png" > "$out/captures/$run/frame.png"

The probe refuses to overwrite a previous run directory. To reproduce using
these exact IDs, use a fresh disposable emulator or separately move only its
specific old B1 subdirectory; never clear logs or unrelated files. The
instrumented 1024 group is 2 warm +5 recorded per backend. The 2048 cap check
is one cold run per build/backend, not a five-repeat benchmark. The independent
warm-control role repeats 2+5 at 1024 without probes; its noninterleaved
comparison is an overhead sanity check, not a strict treatment experiment.
Use a separate process and cold engine setup for each backend. Verify all
minimum groups and control equality by decoding RGB16 rows:

    python3 -B "$tool" report "$out/captures" > "$out/summary.json"
    python3 -B "$tool" report "$out/captures" --warm-control > "$out/summary-with-warm-control.json"

The checker insists on CRC, true PNG16 RGB, correct data sizes, known filter,
non-8-bit precision, frame digest, actual backend and fresh timing identity.
It requires **same backend** RGB16 equality with/without instrumentation,
not PNG metadata equality or inter-backend equivalence. Cross-backend
equality on a reduced AVD render is not proof of the old Adreno full-frame
parity issue. This artifact provides no basis to change default routing,
spectrum, ray count or design. The physical-device run and any proposed
optimization need separate proof.

## First checked run, 2026-12-18

One Android 15/arm64 AVD with DeviceTier LOW, ANGLE/GLES over SwiftShader and
actual Vulkan 1.3.0 SwiftShader FP32. A verified 32,584,144-byte DNG took
roughly 24–29 ms to SHA and 335–387 ms to decode to its 32,554,752 Bayer
bytes in the recorded processes (already local, not SAF/copy timing).

| Observed stage | Vulkan-grain hybrid, 1024×768 median of 5 | ANGLE/GLES, 1024×768 median of 5 |
|---|---:|---:|
| Develop + PNG16 finalization wall, profiled | 3571.39 ms | 3456.91 ms |
| Uninstrumented warm comparison wall | 3530.23 ms | 3408.25 ms |
| Driver Vulkan dispatch stamps | 3007.35 ms (64 bits, 1 ns/tick) | Not invoked |
| CPU Vulkan fence wall inside JNI | 3007.55 ms (overlaps previous row) | Not invoked |
| Native Vk buffer allocation / map-copy in / map-copy out | 1.94 / 1.27 / 2.13 ms | Not invoked |
| Density GL read and implicit wait | 141.58 ms | No separate density read |
| Final GLES draw and existing waits | 201.03 ms | 3240.38 ms (includes inline grain) |
| CPU RGB16 pack / PNG row+temp stage | 52.94 / 120.38 ms | 52.67 / 121.06 ms |

The sequential warm-control differences were +1.17% and +1.43%; intervals
overlap and sessions were not randomized, so these observed shifts cannot
isolate instrumentation overhead. The native **query CPU** bucket alone was
0.368 ms median. A single 2048×1537 AVD tier-cap render (not sensor-native)
confirmed 4 Vulkan strips (512+512+512+1), 12 fresh Vk allocations totaling
50,365,248 B across strips, 25,182,208 B each copy direction, and a final
GL_FLOAT RGBA read of 50,364,416 B into strip buffers; these are payloads and
allocation sizes, not physical bus traffic. Largest observed guest process
HWM in these runs was 353,752 KiB = 345.46 MiB, not source-image or Vulkan
memory alone. Wave/optics shader sources, assets and all generated SPIR-V
were bit-identical across builds.

The four 1024 PNGs and two warming control PNGs decoded to the same RGB16
`fed7c9d2e0ac0a20ecedf21521c57142dc4bafb18bd04af0f05aabdca9eb20d1`.
The four 2048 images decoded to
`30af967d57a764876e310591d5fb8ede761ce627f09d3503c31bd7e39bb348d6`.
VK/GLES equality at both sizes is extra AVD evidence, not a requirement or a
claim about previous hardware. In this **software** setup compute dominates;
the baseline alone does not justify optimizing allocations first or changing
the shader. The physical-device run, native full raster, thermal behavior,
and C's 16 paired exports remain unverified here.
