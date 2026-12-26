#!/usr/bin/env bash
# Test + imzalı derleme + sertifika kontrolü. Yayınlamak için: release.sh --publish notlar.md
set -euo pipefail
cd "$(dirname "$0")/.."

# Yayın anahtarının sertifikası (gizli değildir). Boşsa: anahtar henüz oluşturulmamış.
CERT="$(cat signing-cert.sha256 2>/dev/null | tr -d ': \n' | tr 'A-F' 'a-f' || true)"
if [ "${#CERT}" -ne 64 ]; then
  echo "DUR: android/signing-cert.sha256 yok. Önce README'deki imza adımını yap." >&2
  exit 1
fi

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
[ -f local.properties ] && SDK="$(sed -n 's/^sdk.dir=//p' local.properties)"
export ANDROID_HOME="$SDK"
APKSIGNER="$(ls "$SDK"/build-tools/*/apksigner | sort -V | tail -n 1)"

./gradlew testDebugUnitTest assembleRelease

VERSION="v$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)"
OUT="$(cd ../.. && pwd)/apk/$VERSION"
mkdir -p "$OUT"
# İmza anahtarı yoksa Gradle "-unsigned" APK üretir ve bu dosyalar hiç oluşmaz
publish=()
for pair in "universal:Ezberle.apk" "arm64-v8a:Ezberle-arm64.apk"; do
  apk="app/build/outputs/apk/release/app-${pair%%:*}-release.apk"
  if ! "$APKSIGNER" verify --print-certs "$apk" | grep -q "certificate SHA-256 digest: $CERT"; then
    echo "DUR: $apk doğru anahtarla imzalanmamış. Yayınlama." >&2
    exit 1
  fi
  cp "$apk" "$OUT/${pair#*:}"
  publish+=("$OUT/${pair#*:}")
done
(cd "$OUT" && shasum -a 256 Ezberle*.apk | tee SHA256SUMS.txt)
publish+=("$OUT/SHA256SUMS.txt")
echo "Hazır: $VERSION  $OUT"

if [ "${1:-}" = "--publish" ]; then
  gh release create "$VERSION" "${publish[@]}" --target main --title "Ezberle $VERSION" \
    --notes-file "${2:?Sürüm notu dosyası gerekli}"
fi
