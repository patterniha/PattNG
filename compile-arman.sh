#!/bin/bash
set -o errexit
set -o pipefail
set -o nounset
__dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
__file="${__dir}/$(basename "${BASH_SOURCE[0]}")"
__base="$(basename ${__file} .sh)"

# Builds the Arman core (arman-vpn-client/core, cmd/arman-vpn-core) as the
# standalone program PattNG runs for the Arman/Mozilla chain: the app
# starts it from nativeLibraryDir as libarman.so with
# "-app -embedded -data-dir <filesDir/arman>", the way it runs the Aether
# core (see compile-aether.sh). It is a GOOS=android build, so cgo and the
# NDK's clang do the linking; the binary is a PIE executable named like a
# library so the installer extracts it next to the other cores with
# execute permission (useLegacyPackaging is already on).
#
# Self-contained by default: the script clones armanlife/arman-vpn-client
# at the pinned commit below into .arman-core/, applies
# patches/arman-embedded.patch (the embedded-mode changes this feature
# needs, kept in this repository so the PR builds on its own), and builds
# from there. Point ARMAN_CORE_DIR at an existing core folder to build
# from that checkout instead; it is then used as-is and must already carry
# the embedded changes. The output
# lands in V2rayNG/app/libs/<abi>/libarman.so, the jniLibs folder the app
# packages (sourceSets main jniLibs "libs" in V2rayNG/app/build.gradle.kts);
# set ARMAN_LIBS_DIR to stage it elsewhere instead, the way compile-aether.sh
# stages into libs-aether/ for CI to copy in. ARMAN_VERSION, when set, is
# stamped as the core's version (internal/version.Current); without it the
# core reports the development version 0.0.0.
#
# This script only builds; it is not run by the app or by Gradle.

if [[ -z "${NDK_HOME:-}" || ! -d "$NDK_HOME" ]]; then
  echo "Android NDK: NDK_HOME not found. please set env \$NDK_HOME"
  exit 1
fi
if ! command -v go >/dev/null 2>&1; then
  echo "Go: go not found. install the Go toolchain"
  exit 1
fi

# The upstream Arman commit patches/arman-embedded.patch applies to.
ARMAN_PINNED_COMMIT="dd90ff99e4e2aa3006154ef12a37e58cc0629689"
ARMAN_REPO_URL="${ARMAN_REPO_URL:-https://github.com/armanlife/arman-vpn-client.git}"
ARMAN_PATCH="$__dir/patches/arman-embedded.patch"

if [[ -n "${ARMAN_CORE_DIR:-}" ]]; then
  CORE_DIR="$ARMAN_CORE_DIR"
else
  if ! command -v git >/dev/null 2>&1; then
    echo "git: git not found. install git, or set ARMAN_CORE_DIR to a prepared core folder"
    exit 1
  fi
  if [[ ! -f "$ARMAN_PATCH" ]]; then
    echo "embedded patch not found at $ARMAN_PATCH"
    exit 1
  fi
  # Script-owned work tree: reset to the pinned commit and re-apply the
  # patch on every run, so the build is reproducible and a stale or
  # half-patched tree cannot leak into the binary.
  WORK_DIR="${ARMAN_WORK_DIR:-$__dir/.arman-core}"
  if [[ ! -d "$WORK_DIR/.git" ]]; then
    echo "[arman] cloning $ARMAN_REPO_URL"
    git clone --quiet "$ARMAN_REPO_URL" "$WORK_DIR"
  fi
  git -C "$WORK_DIR" fetch --quiet origin "$ARMAN_PINNED_COMMIT" || \
    git -C "$WORK_DIR" fetch --quiet origin
  git -C "$WORK_DIR" checkout --quiet --force "$ARMAN_PINNED_COMMIT"
  git -C "$WORK_DIR" clean -fdq
  echo "[arman] applying patches/arman-embedded.patch on $ARMAN_PINNED_COMMIT"
  git -C "$WORK_DIR" apply "$ARMAN_PATCH"
  CORE_DIR="$WORK_DIR/core"
fi
if [[ ! -f "$CORE_DIR/go.mod" || ! -f "$CORE_DIR/cmd/arman-vpn-core/main.go" ]]; then
  echo "Arman core sources not found at $CORE_DIR"
  exit 1
fi
# Absolute from here: the build runs with go build -C, which would resolve a
# relative output path inside the core folder instead of where it was meant.
CORE_DIR="$(cd "$CORE_DIR" && pwd)"

# The core's go.mod names the Go it needs; an older toolchain stops here
# with a clear message instead of downloading one mid-build.
REQUIRED_GO="$(sed -n 's/^go[[:space:]][[:space:]]*\([0-9][0-9.]*\).*/\1/p' "$CORE_DIR/go.mod" | head -1)"
INSTALLED_GO="$(go version | sed -n 's/^go version go\([0-9][0-9.]*\).*/\1/p')"
if [[ -z "$REQUIRED_GO" || -z "$INSTALLED_GO" ]]; then
  echo "could not read the Go versions (go.mod wants '$REQUIRED_GO', go reports '$INSTALLED_GO')"
  exit 1
fi
# version_at_least HAVE WANT: dotted numeric versions, compared part by
# part (sort -V is not on every host this runs on).
version_at_least () {
  local have=(${1//./ }) want=(${2//./ }) i
  for i in 0 1 2; do
    if (( ${have[i]:-0} > ${want[i]:-0} )); then return 0; fi
    if (( ${have[i]:-0} < ${want[i]:-0} )); then return 1; fi
  done
  return 0
}
if ! version_at_least "$INSTALLED_GO" "$REQUIRED_GO"; then
  echo "Go $REQUIRED_GO or newer is needed for the Arman core (go.mod), this is go$INSTALLED_GO"
  exit 1
fi
echo "[arman] building with go$INSTALLED_GO (go.mod wants go$REQUIRED_GO)"

# The same ABIs the Aether core is built for; see compile-aether.sh. The
# app hides the Arman chain on an ABI that ships without the binary.
# 32-bit x86 is left out on purpose, as there.
ABIS="armeabi-v7a arm64-v8a x86_64"
# The app's minSdk (V2rayNG/app/build.gradle.kts): the NDK clang target's
# API level, so the binary runs on every Android the app does.
API_LEVEL=29

goarch_for () {
  case "$1" in
    armeabi-v7a) echo "arm" ;;
    arm64-v8a)   echo "arm64" ;;
    x86_64)      echo "amd64" ;;
    *) echo "unsupported abi: $1" >&2; exit 1 ;;
  esac
}

goarm_for () {
  case "$1" in
    armeabi-v7a) echo "7" ;;
    *)           echo "" ;;
  esac
}

triple_for () {
  case "$1" in
    armeabi-v7a) echo "armv7-linux-androideabi" ;;
    arm64-v8a)   echo "aarch64-linux-android" ;;
    x86_64)      echo "x86_64-linux-android" ;;
    *) echo "unsupported abi: $1" >&2; exit 1 ;;
  esac
}

clang_for () {
  case "$1" in
    armeabi-v7a) echo "armv7a-linux-androideabi$API_LEVEL" ;;
    *)           echo "$(triple_for "$1")$API_LEVEL" ;;
  esac
}

case "$(uname -s)" in
  Darwin) HOST_TAG_CANDIDATES="darwin-arm64 darwin-x86_64" ;;
  *)      HOST_TAG_CANDIDATES="linux-x86_64 linux-arm64" ;;
esac

TOOLCHAIN=""
for candidate in $HOST_TAG_CANDIDATES; do
  if [[ -d "$NDK_HOME/toolchains/llvm/prebuilt/$candidate/bin" ]]; then
    TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/$candidate/bin"
    break
  fi
done
if [[ -z "$TOOLCHAIN" ]]; then
  echo "no llvm toolchain under $NDK_HOME/toolchains/llvm/prebuilt"
  exit 1
fi
for tool in llvm-readelf; do
  if [[ ! -x "$TOOLCHAIN/$tool" ]]; then
    echo "NDK tool not found: $TOOLCHAIN/$tool"
    exit 1
  fi
done

OUT_DIR="${ARMAN_LIBS_DIR:-$__dir/V2rayNG/app/libs}"
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

LDFLAGS="-s -w -buildid="
if [[ -n "${ARMAN_VERSION:-}" ]]; then
  # It lands inside the -ldflags string, where a space or quote would split
  # into further linker flags.
  if [[ ! "$ARMAN_VERSION" =~ ^[A-Za-z0-9._+-]+$ ]]; then
    echo "ARMAN_VERSION must be a plain version string, not: $ARMAN_VERSION"
    exit 1
  fi
  LDFLAGS="$LDFLAGS -X github.com/armanlife/arman-vpn-client/core/internal/version.Current=$ARMAN_VERSION"
fi
# 16 KB page alignment, as the Aether core is linked: Android devices
# with 16 KB pages refuse a binary aligned for 4 KB only.
LDFLAGS="$LDFLAGS -extldflags \"-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384\""

for abi in $ABIS; do
  goarch="$(goarch_for "$abi")"
  goarm="$(goarm_for "$abi")"
  clang_target="$(clang_for "$abi")"

  if [[ ! -x "$TOOLCHAIN/$clang_target-clang" ]]; then
    echo "NDK clang not found: $TOOLCHAIN/$clang_target-clang"
    exit 1
  fi

  mkdir -p "$OUT_DIR/$abi"
  staged="$OUT_DIR/$abi/libarman.so"
  building="$OUT_DIR/$abi/.libarman.so.building"
  rm -f "$building"

  echo "[arman] building the core for $abi (android/$goarch${goarm:+ v$goarm})"
  # GOTOOLCHAIN=local: the version check above is the gate, the build
  # must not fetch another toolchain. -buildvcs=false: the stamp would
  # read the Arman checkout's git state, which a packaged build may not
  # have. -buildmode=pie: Android runs only position-independent
  # executables. Module downloads, when the cache is cold, are go's own.
  build_env=(
    GOTOOLCHAIN=local
    CGO_ENABLED=1
    GOOS=android
    GOARCH="$goarch"
    CC="$TOOLCHAIN/$clang_target-clang"
    CXX="$TOOLCHAIN/$clang_target-clang++"
  )
  if [[ -n "$goarm" ]]; then
    build_env+=(GOARM="$goarm")
  fi
  env "${build_env[@]}" \
    go build -C "$CORE_DIR" -trimpath -buildvcs=false -buildmode=pie \
      -ldflags "$LDFLAGS" -o "$building" ./cmd/arman-vpn-core

  if [[ ! -f "$building" ]]; then
    echo "arman binary missing for $abi: $building"
    exit 1
  fi

  # A program Android will start: a PIE (ELF type DYN), needing only
  # libraries Android itself ships. The NDK's C++ runtime is not one of
  # them (see compile-aether.sh).
  elf_type="$("$TOOLCHAIN/llvm-readelf" --file-header "$building" | sed -n 's/.*Type:[[:space:]]*\([A-Z]*\).*/\1/p' | head -1)"
  if [[ "$elf_type" != "DYN" ]]; then
    echo "the core for $abi is not a PIE executable (ELF type $elf_type); Android would refuse to run it"
    rm -f "$building"
    exit 1
  fi
  needed="$("$TOOLCHAIN/llvm-readelf" --dynamic-table "$building" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')"
  echo "[arman] the core for $abi needs:" $needed
  if grep -qx 'libc++_shared.so' <<< "$needed"; then
    echo "the core for $abi needs libc++_shared.so, which Android does not ship"
    rm -f "$building"
    exit 1
  fi

  chmod 0755 "$building"
  mv "$building" "$staged"
done

echo "[arman] staged:"
for abi in $ABIS; do
  ls -la "$OUT_DIR/$abi/libarman.so"
done
