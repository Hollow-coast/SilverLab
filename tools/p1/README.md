# Physical pipeline regression probes

Run from the root with ANDROID_HOME and JDK 17 configured. Use an unused absolute build directory outside the repository. GRADLE can point to an installed Gradle 8.9 binary. The probe APK contains a single launcher-less activity and requests no camera or storage permission.

    bash tools/p1/build-probe.sh /tmp/silverlab-p1
    adb install /tmp/silverlab-p1/app/build/outputs/apk/debug/app-debug.apk
    adb shell am start -n com.silverlab.film.p1probe/com.silverlab.film.Probe
    adb logcat -s P1Probe:I P2Probe:I P2IT8:I

Wait for P1 PASS then P2 DONE, or FAIL from the new process. Remove only the test package with
`adb uninstall com.silverlab.film.p1probe`. The app compares 128×128 synthetic linear RGB16 fields, with grain, denoise, vignette and halation off. The check covers the centre pixel, 23 stocks, four RGB fields, three development settings and two output modes. It checks the direction of print contrast and push on Endura plus highlight separation on a negative. P2 then requires Vulkan and checks actual grain output against GLES. See ../p2/README.md for optional IT8 data.

On a Mac with Metal run `swift tools/p1/MetalGrain.swift` to check green-channel Portra 400 density with 1/4/16 rays and highlight latitude at H=1/2/4. The probe uses float textures and the Metal kernel directly. It does not test the iPhone camera pipeline.

Metal profile files in app/src/main/assets/filmprofiles/metal are derived from Fotufilm SLFP inputs (CC BY-SA 4.0, see the parent manifest for credit and revision). Regenerate with `UPDATE_METAL_PROFILES=1 ./gradlew :app:testDebugUnitTest --rerun --tests '*MetalProfileTest'`, then repeat without the environment variable to verify.
