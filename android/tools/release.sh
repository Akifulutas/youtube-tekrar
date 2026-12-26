#!/usr/bin/env bash
# Test + imzalı derleme + sertifika kontrolü. Yayınlamak için: release.sh --publish "Sürüm notu"
set -euo pipefail
cd "$(dirname "$0")/.."

CERT="78d70fbaf21a52c1c0e0c13ee9e82a0ef4f5f75ee1c4a6830e456bd674ab5b81"
OUT="../Yaseminin-Kuran-Tekrarlayicisi-arm64.apk"  # git yok sayar

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
[ -f local.properties ] && SDK="$(sed -n 's/^sdk.dir=//p' local.properties)"
export ANDROID_HOME="$SDK"
APKSIGNER="$(ls "$SDK"/build-tools/*/apksigner | sort -V | tail -n 1)"

./gradlew testDebugUnitTest assembleRelease

# İmza anahtarı yoksa Gradle "-unsigned" APK üretir ve bu dosya hiç oluşmaz
APK="app/build/outputs/apk/release/app-arm64-v8a-release.apk"
if ! "$APKSIGNER" verify --print-certs "$APK" | grep -q "certificate SHA-256 digest: $CERT"; then
  echo "DUR: APK doğru anahtarla imzalanmamış. Yayınlama." >&2
  exit 1
fi
cp "$APK" "$OUT"
VERSION="v$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)"
echo "Hazır: $VERSION  $(cd .. && pwd)/${OUT#../}"

if [ "${1:-}" = "--publish" ]; then
  gh release create "$VERSION" "$OUT" --target main --title "$VERSION" --notes "${2:?Sürüm notu gerekli}"
fi
