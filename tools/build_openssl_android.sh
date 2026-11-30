#!/usr/bin/env bash
# Compila OpenSSL (solo libcrypto statica) per Android, usata dal modulo nativo AirPlay di PeterCast.
#   tools/build_openssl_android.sh [cartella_output] [ABI...]
# Richiede: ANDROID_NDK_ROOT (o ANDROID_NDK_HOME / ANDROID_NDK_LATEST_HOME), make, perl, curl.
# Output: <out>/<ABI>/{lib/libcrypto.a,include/openssl/*.h}
set -euo pipefail

VERSION="openssl-3.5.9"          # LTS (supporto fino al 2030)
SHA256="603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a"
API=25                           # minSdk dell'app (Fire OS 6)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/build/openssl-android}"; shift || true
ABIS=("$@"); [ ${#ABIS[@]} -gt 0 ] || ABIS=(armeabi-v7a arm64-v8a x86 x86_64)
NDK="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}}"
[ -d "$NDK" ] || { echo "NDK non trovato: imposta ANDROID_NDK_ROOT" >&2; exit 2; }
export ANDROID_NDK_ROOT="$NDK"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -d "$TC" ] || TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
export PATH="$TC:$PATH"

WORK="${OPENSSL_WORK:-$ROOT/build/openssl-src}"
mkdir -p "$WORK" "$OUT"
TGZ="$WORK/$VERSION.tar.gz"
if [ ! -f "$TGZ" ]; then
  curl -sSfL -o "$TGZ.part" "https://github.com/openssl/openssl/releases/download/$VERSION/$VERSION.tar.gz"
  mv "$TGZ.part" "$TGZ"
fi
echo "$SHA256  $TGZ" | sha256sum -c - >/dev/null || { echo "SHA-256 di $TGZ NON corrisponde: interrotto" >&2; rm -f "$TGZ"; exit 3; }
[ -d "$WORK/$VERSION" ] || tar -xzf "$TGZ" -C "$WORK"

JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)"
for abi in "${ABIS[@]}"; do
  case "$abi" in
    armeabi-v7a) target=android-arm ;;
    arm64-v8a)   target=android-arm64 ;;
    x86)         target=android-x86 ;;
    x86_64)      target=android-x86_64 ;;
    *) echo "ABI sconosciuto: $abi" >&2; exit 4 ;;
  esac
  dest="$OUT/$abi"
  if [ -f "$dest/lib/libcrypto.a" ] && [ -f "$dest/.version" ] && [ "$(cat "$dest/.version")" = "$VERSION-api$API" ]; then
    echo "== $abi: già compilato ($VERSION)"; continue
  fi
  echo "== $abi ($target, API $API)"
  b="$WORK/build-$abi"; rm -rf "$b"; mkdir -p "$b"
  ( cd "$b"
    "$WORK/$VERSION/Configure" "$target" -D__ANDROID_API__=$API -fPIC \
      no-shared no-tests no-apps no-docs no-dso no-engine no-module no-ssl3 no-comp no-ui-console \
      no-legacy no-quic > configure.log 2>&1 || { tail -30 configure.log; exit 5; }
    make -j"$JOBS" build_libs > make.log 2>&1 || { tail -40 make.log; exit 6; }
  )
  rm -rf "$dest"; mkdir -p "$dest/lib" "$dest/include"
  cp "$b/libcrypto.a" "$dest/lib/"
  cp -r "$WORK/$VERSION/include/openssl" "$dest/include/"
  cp "$b"/include/openssl/*.h "$dest/include/openssl/"   # header generati (configuration.h, opensslv.h, ...)
  echo "$VERSION-api$API" > "$dest/.version"
  ls -la "$dest/lib/libcrypto.a"
done
echo "OpenSSL pronto in $OUT"
