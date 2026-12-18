#!/bin/bash
# Build an isolated, camera-free probe. The user chooses where to put the copy.
set -euo pipefail
cd "$(dirname "$0")/../.."
dest="${1:?Supply an unused absolute directory outside the repository}"
[[ "$dest" == /* && ! -e "$dest" ]] || exit 2
mkdir -p "$dest/app"
cp -R gradle gradlew *.gradle.kts gradle.properties "$dest/"
cp -R app/src app/build.gradle.kts app/proguard-rules.pro "$dest/app/"
cp tools/p1/Probe.kt "$dest/app/src/main/java/com/silverlab/film/"
cp tools/p2/{Aperture,RawExport}.kt "$dest/app/src/main/java/com/silverlab/film/"
cp tools/p1/AndroidManifest.xml "$dest/app/src/main/"
if [[ -n "${IT8_DIR:-}" ]]; then
    mkdir -p "$dest/app/src/main/assets/it8"
    cp "$IT8_DIR"/{Portra160,Portra400,Ektar100}.txt "$dest/app/src/main/assets/it8/"
fi
cd "$dest"
# The probe must stay isolated even when silverlabDeviceTest is set.
sed -i.bak '/^[[:space:]]*applicationId = .*"com.silverlab.film"$/s/applicationId = .*/applicationId = "com.silverlab.film.p1probe"/' app/build.gradle.kts
grep -q 'applicationId = "com.silverlab.film.p1probe"' app/build.gradle.kts
"${GRADLE:-./gradlew}" :app:assembleDebug
