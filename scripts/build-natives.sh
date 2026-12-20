#!/usr/bin/env bash
# Build the libzt JNI library for the host platform and place it where the
# Gradle build bundles it: natives/ztlink/natives/<platform>/<lib>.
#
# Usage: scripts/build-natives.sh [macos-arm64|macos-x64|linux-x64|windows-x64]
#   macOS can build either arch; Linux and Windows build the host arch only.
#   On Windows run it from Git Bash with Visual Studio 2022 installed.
# Requires: cmake, a C/C++ toolchain, a JDK (JAVA_HOME) for JNI headers.
#
# The libzt submodule is never modified in place: patches/libzt-*.patch are applied
# to a copy of its sources under build/libzt-src.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
UPSTREAM="$ROOT/ext/libzt"
if [[ ! -f "$UPSTREAM/ext/ZeroTierOne/version.h" ]]; then
  git -C "$ROOT" submodule update --init --recursive
fi

# Patched copy of the sources (re-created every run so patches always apply cleanly).
SRC="$ROOT/build/libzt-src"
rm -rf "$SRC"
mkdir -p "$SRC"
(cd "$UPSTREAM" && tar --exclude=.git -cf - .) | (cd "$SRC" && tar -xf -)
for p in "$ROOT"/patches/libzt-*.patch; do
  [[ -e "$p" ]] || continue
  (cd "$SRC" && patch -p1 --forward --quiet < "$p")
  echo "applied $(basename "$p")"
done

host_platform() {
  case "$(uname -s)-$(uname -m)" in
    Darwin-arm64) echo macos-arm64 ;;
    Darwin-x86_64) echo macos-x64 ;;
    Linux-x86_64) echo linux-x64 ;;
    MINGW*-x86_64|MSYS*-x86_64|CYGWIN*-x86_64) echo windows-x64 ;;
    *) echo "unsupported host $(uname -s)-$(uname -m)" >&2; exit 1 ;;
  esac
}

PLATFORM="${1:-$(host_platform)}"
EXTRA=()
case "$PLATFORM" in
  macos-arm64) LIB=libzt.dylib; EXTRA+=(-DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=11.0) ;;
  macos-x64)   LIB=libzt.dylib; EXTRA+=(-DCMAKE_OSX_ARCHITECTURES=x86_64 -DCMAKE_OSX_DEPLOYMENT_TARGET=10.15) ;;
  linux-x64)   LIB=libzt.so
               # Don't depend on the player's libstdc++ version.
               EXTRA+=(-DCMAKE_SHARED_LINKER_FLAGS="-static-libstdc++ -static-libgcc") ;;
  windows-x64) LIB=zt.dll
               # Static MSVC runtime: no dependency on an installed VC++ redistributable.
               EXTRA+=(-G "Visual Studio 17 2022" -A x64
                       -DCMAKE_POLICY_DEFAULT_CMP0091=NEW
                       "-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded\$<\$<CONFIG:Debug>:Debug>") ;;
  *) echo "unknown platform $PLATFORM" >&2; exit 1 ;;
esac

if [[ -z "${JAVA_HOME:-}" && "$(uname -s)" == Darwin ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home)"
fi

BUILD="$ROOT/build/native-cmake/$PLATFORM"
cmake -S "$SRC" -B "$BUILD" \
  -DZTS_ENABLE_JAVA=True \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
  "${EXTRA[@]}"
cmake --build "$BUILD" --target zt-shared --config Release -j "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

OUT="$ROOT/natives/ztlink/natives/$PLATFORM"
mkdir -p "$OUT"
case "$PLATFORM" in
  windows-*) cp "$BUILD/lib/Release/zt-shared.dll" "$OUT/$LIB" ;;
  linux-*)   cp "$BUILD/lib/$LIB" "$OUT/$LIB"; strip --strip-unneeded "$OUT/$LIB" ;;
  macos-*)   cp "$BUILD/lib/$LIB" "$OUT/$LIB"; strip -x "$OUT/$LIB" ;;
esac
echo "built $OUT/$LIB"
