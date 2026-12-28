#!/usr/bin/env bash
# Test + imzalı derleme + sertifika kontrolü. Yayınlamak için: release.sh --publish notlar.md
set -euo pipefail

PUBLISH=false
NOTES=""
if [ "${1:-}" = "--publish" ]; then
  PUBLISH=true
  NOTES_ARG="${2:?Sürüm notu dosyası gerekli}"
  if [ ! -f "$NOTES_ARG" ]; then
    echo "DUR: Sürüm notu dosyası bulunamadı: $NOTES_ARG" >&2
    exit 1
  fi
  NOTES="$(cd "$(dirname "$NOTES_ARG")" && pwd)/$(basename "$NOTES_ARG")"
fi

cd "$(dirname "$0")/.."

if [ "$PUBLISH" = true ]; then
  if [ -n "$(git status --porcelain)" ]; then
    echo "DUR: Depoda commit edilmemiş değişiklik var." >&2
    exit 1
  fi
  git fetch origin main --quiet
  if [ "$(git rev-parse HEAD)" != "$(git rev-parse origin/main)" ]; then
    echo "DUR: Yerel HEAD, origin/main ile eşleşmiyor. Önce push et." >&2
    exit 1
  fi
fi

# Yayın anahtarının sertifikası (gizli değildir). Boşsa: anahtar henüz oluşturulmamış.
CERT="$(cat signing-cert.sha256 2>/dev/null | tr -d ': \n' | tr 'A-F' 'a-f' || true)"
if [ "${#CERT}" -ne 64 ]; then
  echo "DUR: android/signing-cert.sha256 yok. Önce README'deki imza adımını yap." >&2
  exit 1
fi

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ -f local.properties ]; then
  LOCAL_SDK="$(sed -n 's/^sdk.dir=//p' local.properties)"
  [ -n "$LOCAL_SDK" ] && SDK="$LOCAL_SDK"
fi
export ANDROID_HOME="$SDK"
APKSIGNER="$(ls "$SDK"/build-tools/*/apksigner | sort -V | tail -n 1)"

./gradlew testDebugUnitTest assembleRelease

VERSION="v$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)"
OUT="$(cd ../.. && pwd)/apk/$VERSION"
mkdir -p "$OUT"
# İmza anahtarı yoksa Gradle "-unsigned" APK üretir ve bu dosyalar hiç oluşmaz
publish=()
for pair in "arm64-v8a:Ezberle-arm64.apk"; do
  apk="app/build/outputs/apk/release/app-${pair%%:*}-release.apk"
  certs="$("$APKSIGNER" verify --print-certs "$apk")"
  if ! grep -Fq "certificate SHA-256 digest: $CERT" <<< "$certs"; then
    echo "DUR: $apk doğru anahtarla imzalanmamış. Yayınlama." >&2
    exit 1
  fi
  cp "$apk" "$OUT/${pair#*:}"
  publish+=("$OUT/${pair#*:}")
done
(cd "$OUT" && shasum -a 256 Ezberle-arm64.apk | tee SHA256SUMS.txt)
publish+=("$OUT/SHA256SUMS.txt")
echo "Hazır: $VERSION  $OUT"

if [ "$PUBLISH" = true ]; then
  gh release create "$VERSION" "${publish[@]}" --target main --title "Ezberle $VERSION" \
    --notes-file "$NOTES"
fi
