# Scan and GPU checks

Use JDK 17, Android SDK, Python with NumPy and a Vulkan phone. Run :app:assembleDebug first from the project root. Put each arufahc/negicc revision 81d8e02465928f7be44e2c4f4b72dfd3a2bd6312 profiles/NAME-A7R4-D65/bundle.json into $DATA/NAME.json for NAME in Portra400, Portra160, Ektar100. Set HP5 to grainifier/grainifier revision 671c52f5c674bd7bfe19473f1dfe1f1f37292e91 grainifier/profiles/hp5-plus-ei1600-1pass.json. Use absolute paths.

    out=$(mktemp -d)
    mkdir "$out/it8"
    python3 tools/p2/scan_validation.py "$DATA" "$out/it8"
    IT8_DIR="$out/it8" bash tools/p1/build-probe.sh "$out/probe"
    adb install "$out/probe/app/build/outputs/apk/debug/app-debug.apk"
    adb shell am start -n com.silverlab.film.p1probe/com.silverlab.film.Probe

After P2Probe DONE for this run:

    adb logcat -d -s P1Probe:I P2Probe:I P2IT8:I > "$out/device.log"
    python3 tools/p2/check_device.py "$out/device.log" "$out" "$HP5"
    adb uninstall com.silverlab.film.p1probe

Only synthetic target RGB and exposure reach the phone. The held-out 64 patches at ±2 EV per stock come from the same series. Display errors are in 8-bit channel values. HP5 is a reproduction check against fitted statistics at 4000 dpi.

## Full RAW and independent checks

Use raw.pixls.us entry 4128, OnePlus A6003 4656x3496, CC0, SHA-256 14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d.
With the isolated probe installed on a HIGH tier device, run each start separately, waiting for RawExport DONE in logcat. The probe creates and deletes its own temporary gallery JPEG. Copy the files before uninstalling.

    pkg=com.silverlab.film.p1probe
    adb shell run-as "$pkg" mkdir -p files
    adb shell -T run-as "$pkg" tee files/full.dng <full.dng >/dev/null
    adb shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez raw true
    adb shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez raw false
    for f in GLES.rgb GLES.jpg VULKAN.rgb VULKAN.jpg; do adb exec-out run-as "$pkg" cat "files/$f" >"$out/$f"; done
    python3 tools/p2/check_raw.py "$out"

Requires Pillow and NumPy. For aperture testing use --ef aperture 0.533 instead of --ez raw. See Aperture:I for 4096 disk samples per stock. Calibration uses a 6 um pitch, 16 rays, green transmission and a discrete 48 um disk. FilmStock.grainStrength scales the physical residual. RMS targets for Portra, Ektar, Gold, Ultramax, Vision3, CineStill and Ilford remain estimates. Do not equate PGI with diffuse RMS. Superia 400 uses X-TRA as a proxy.

Run python3 -B tools/p2/external_check.py "$TRI" with the TriLED bundles named as for D65. Compare relative green density to the uncorrected engine, not the D65 matrix. This tests a different scan light, not independent film rolls. The HP5 sheet check uses Fig. 1 of https://www.fotografie-in-schwarz-weiss.de/images/stories/fotografie/filme-eintesten/HP5-Test/HP5-PLUS-Test-3.pdf and tests contrast only.

## Portra 160, Vulkan and power spectra

Run python3 tools/p2/portra160.py /path/to/e4051.pdf with NumPy and PyMuPDF. The program checks the hash of Kodak E-4051 rev 1-25 before interpreting the vector paths on page 4. Regenerate Metal profiles as in tools/p1/README.md. Refit the D65 matrix with scan_validation.py after rebuilding Kotlin. Keep the 64 withheld patch IDs and ±2 EV out of the fit. Do not fit on the TriLED check.

To reproduce the scan measurements, use the 4K ProRes clips from https://freefilmgrain.org/grain/16mm-250d/ and https://freefilmgrain.org/grain/16mm-500t/ as 250d.mov and 500t.mov in an absolute $DATA directory. No source frames are packaged. From the project root on a Mac with Metal, after assembleDebug:

    for f in 250d 500t; do
      ffmpeg -i "$DATA/$f.mov" -frames:v 2 -f rawvideo -pix_fmt gray16le "$DATA/$f.gray"
    done
    swiftc tools/p2/GrainSpectrum.swift -o "$DATA/field"
    java -cp "app/build/tmp/kotlin-classes/debug:app/src/main/resources:$KOTLIN_STDLIB_JAR" tools/p2/DensityReference.java --grain > "$DATA/params"
    python3 -B tools/p2/stock_spectra.py "$DATA" > "$DATA/simulated.csv"
    python3 -B tools/p2/scan_spectrum.py "$DATA"

The first frame supplies the axis-symmetric kernel fit, the second is a same-clip check. The Power Spectral Density (PSD) comparison uses 128-pixel Hann windows and 11 annuli from 0.04 to 0.48 cycles/pixel. Subtract mean dB to test shape without assuming scanner gamma or absolute exposure. The 3.05 µm pitch assumes 12.5 mm across 4096 pixels. Measured amplitude, colour and density dependence are unavailable. The 48 µm amplitude targets are estimates. Stock spectra CSV contains only simulations at 6 µm sampling. The Swift harness translates the shared GLSL analytically to Metal for offline tests.

VulkanCheck.cpp links against EGL/GLES3, the production vulkan_engine.cpp and the generated Android SPIR-V headers from the arm64 debug CMake build. On macOS, provide a temporary android/log.h shim for __android_log_print, substitute the absolute MoltenVK dylib path for libvulkan.so in a temporary engine copy, and link ANGLE libEGL and libGLESv2. Build with assertions enabled and run from project root. Compare the signed RGBA16F residuals before display encoding. The 512-wide reference calls use reserved[0] for the absolute X offset, production strips use reserved[1] for Y. The split timing includes repeated allocations and is not an old-build benchmark. Use the same input and SPIR-V with the previous and current native dispatch implementations to isolate scheduling.

## Android 0.42 repeated master export regression

Use the same isolated probe and public full.dng as above. Run each backend separately, waiting for the matching D76 DONE line in RawExport before starting the next one. Treat a P1Probe FAIL, a missing DONE or an unexpected backend as failure. Use a fresh output directory to avoid stale results.

    adb shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez masters true
    adb shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez masters false
    for tag in VULKAN GLES; do
      for ext in .png .tif .slneg -tmax100.png -velvia50.png; do
        adb exec-out run-as "$pkg" cat "files/$tag$ext" > "$out/$tag$ext"
      done
    done
    python3 tools/p2/check_masters.py "$out"
    adb shell am start -S -n "$pkg/com.silverlab.film.Probe" --ez lab true

The master checks use numpy, tifffile, pypng and Pillow. Each run exports PNG16 then TIFF16 on the same engine, renders two RMS48 + conservative optics previews and round-trips the D-76 archive. D-76 uses its own GLES path in both runs. The lab check uses the GLES outputs, exercises recipe storage, contact sheet and transmission, then displays the production Research Lab control. It does not open a camera or use a personal roll.

### Android v0.42 sparse Vulkan/GLES diagnosis

This stages separate, camera-free **temporary** Android builds. It does not patch
the original checkout, iOS, SensorLab, or original application. Use JDK 17,
the local Android SDK and Gradle wrapper (or local 8.9 with --offline). For
the original FULL case choose only raw.pixls.us **#4128** (OnePlus A6003, CC0);
the command below rejects any other bytes. Keep trace data private until
reviewed. AVD software drivers and physical Adreno are different evidence.

    tool=tools/p2/v042_gpu_parity.py
    raw=_devlog/science/v0.41/inputs/raw/full.dng
    work=$(mktemp -d)
    python3 "$tool" verify-input "$raw"
    python3 "$tool" points _devlog/qa/v042/sensor/residual.csv "$work/targets.csv"
    python3 "$tool" prepare trace "$work/trace"
    python3 "$tool" prepare rgb-control "$work/rgb-control"
    (cd "$work/trace" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true)
    (cd "$work/rgb-control" && ./gradlew --offline :app:assembleDebug -PsilverlabDeviceTest=true)

With a pre-authorized ADB target, explicitly select its serial (adb -s "$serial"
for **every** command). Confirm that aapt dump badging <apk> identifies
**com.silverlab.film.test042** before installing either **Debug** APK. Do not
start SensorLab, record anything, or read/delete unrelated device files.
Probe uses only these sandbox paths and writes no MediaStore entries:

1. Install the trace Debug APK. Run run-as com.silverlab.film.test042 mkdir -p files
   and stream the verified public DNG to files/full.dng and the selected CSV to
   files/targets.csv via the same application sandbox. For example:

       adb -s "$serial" shell "run-as com.silverlab.film.test042 sh -c 'cat > files/full.dng'" < "$raw"
       adb -s "$serial" shell "run-as com.silverlab.film.test042 sh -c 'cat > files/targets.csv'" < "$work/targets.csv"
       adb -s "$serial" shell run-as com.silverlab.film.test042 sha256sum files/full.dng

2. Confirm the stored RAW checksum, then launch the trace. Require the exact
   log marker **v042 typed taps DONE Vulkan=true** before pulling the CSV.
   Scope logs to the current process ID after this launch. Probe clears only
   its own previous trace CSV before reading the RAW.

       adb -s "$serial" shell am start -S -n com.silverlab.film.test042/com.silverlab.film.Probe --ez parity true
       pid=$(adb -s "$serial" shell pidof com.silverlab.film.test042 | tr -d '\r')
       adb -s "$serial" logcat -d --pid="$pid" -s RawExport:I P1Probe:E AndroidRuntime:E
       adb -s "$serial" exec-out run-as com.silverlab.film.test042 cat files/trace.csv > "$work/trace.csv"

3. Install the RGB control Debug APK, retaining the probe inputs. Launch the
   same activity with the control flag; require **v042 RGB16 sparse DONE**
   before pulling both control CSVs.
   Use the new process ID after this launch as above; only the two previous
   control CSVs in this package are cleared at its start.

       adb -s "$serial" shell am start -S -n com.silverlab.film.test042/com.silverlab.film.Probe --ez sparse-rgb true
       adb -s "$serial" exec-out run-as com.silverlab.film.test042 cat files/sample-gles.csv > "$work/sample-gles.csv"
       adb -s "$serial" exec-out run-as com.silverlab.film.test042 cat files/sample-vulkan.csv > "$work/sample-vulkan.csv"

4. Compare both controls with the same trace and retain the actual
   backend/driver, package and tool hashes, provenance JSON from both scratch
   copies and the source and archive checksums with the report.

       python3 "$tool" compare "$work/trace.csv" --gles-rgb16 "$work/sample-gles.csv" --vulkan-rgb16 "$work/sample-vulkan.csv"

The diagnostic records full-quality pre-grain normD, the shared 1/2048 grain
input, actual half-float transport, both residuals before and after the
existing 1/4096 quantizer, and actual gl_FragCoord.xy as Float32 bits. The
absolute export raster retains all 4656×3496 coordinates and a 16-ray field,
but only selected pixels are drawn or dispatched. Top-down TIFF/PNG row
numbers equal the offscreen FBO row number here; do not flip by screen
origin. Samples include the prior 111 error locations and known row-strip
boundary controls; they do not prove full-strip behavior. The separately
built RGB control uses byte-unchanged production shaders and the production
RGBA16F read/packing path, inserting exactly the verified half-float grain
input at the traced positions. The control bypasses the rest of the full
Vulkan transfer, so a zero sparse result is **not** a full-frame comparison,
nor a replacement for the untouched PNG16/TIFF16 and long-soak checks.
Do not infer a production fix, physical profile, or device calibration from
this tool.
