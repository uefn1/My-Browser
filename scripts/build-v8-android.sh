#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="${V8_WORK_DIR:-$ROOT/.v8-build}"
DEPOT_TOOLS="$WORK/depot_tools"
CHECKOUT="$WORK/v8"
OUT="$CHECKOUT/out.gn/android.arm64.release"
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
NDK_ROOT="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"

if [[ -z "$ANDROID_SDK_ROOT" ]]; then
  echo "Set ANDROID_SDK_ROOT (or ANDROID_HOME)" >&2
  exit 2
fi

if [[ -z "$NDK_ROOT" || ! -d "$NDK_ROOT" ]]; then
  NDK_ROOT=""
  for candidate in "$ANDROID_SDK_ROOT/ndk/27.2.12479018" "$ANDROID_SDK_ROOT/ndk-bundle"; do
    if [[ -d "$candidate" ]]; then NDK_ROOT="$candidate"; break; fi
  done
fi
if [[ -z "$NDK_ROOT" || ! -d "$NDK_ROOT" ]]; then
  echo "Android NDK not found under $ANDROID_SDK_ROOT/ndk" >&2
  find "$ANDROID_SDK_ROOT" -maxdepth 4 -name source.properties -print >&2 || true
  exit 2
fi

mkdir -p "$WORK"
if [[ ! -d "$DEPOT_TOOLS/.git" ]]; then
  git clone https://chromium.googlesource.com/chromium/tools/depot_tools.git "$DEPOT_TOOLS"
fi
export PATH="$DEPOT_TOOLS:$PATH"

# First invocation bootstraps depot_tools' bundled Python metadata.
# Do not disable updates until this bootstrap has completed.
gclient --version
export DEPOT_TOOLS_UPDATE=0

if [[ ! -d "$CHECKOUT/.git" ]]; then
  cd "$WORK"
  fetch --nohooks v8
fi
cd "$CHECKOUT"
if [[ -n "${V8_REVISION:-}" ]]; then git checkout "$V8_REVISION"; fi
printf 'Building V8 revision: '
git rev-parse HEAD

cat > "$WORK/.gclient" <<'GCLIENT'
solutions = [
  {
    "name": "v8",
    "url": "https://chromium.googlesource.com/v8/v8.git",
    "managed": False,
    "custom_deps": {},
  },
]
target_os = ["android"]
GCLIENT

gclient sync --nohooks
gn gen "$OUT" --args="
target_os = \"android\"
target_cpu = \"arm64\"
v8_target_cpu = \"arm64\"
is_debug = false
is_component_build = false
v8_monolithic = true
v8_monolithic_for_shared_library = true
v8_use_external_startup_data = false
use_custom_libcxx = false
v8_enable_sandbox = false
symbol_level = 0
v8_enable_i18n_support = false
# Android standalone build does not package V8 Rust Temporal dependencies.
v8_enable_temporal_support = false
# Export self-contained static archives; thin archives reference object files
# outside the archive and those files are not preserved by Actions artifacts.
use_thin_archive = false
android_ndk_root = \"$NDK_ROOT\"
"
ninja -C "$OUT" v8_monolith v8_libplatform v8_libbase

DEST="$ROOT/app/src/main/cpp/v8/arm64-v8a"
mkdir -p "$DEST/include" "$ROOT/app/src/main/assets/licenses"
cp -a "$CHECKOUT/include/." "$DEST/include/"
# V8's POSIX static libraries are thin archives. Convert them to regular
# self-contained archives before crossing the GitHub Actions artifact boundary.
LLVM_AR="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar"
for lib in libv8_monolith.a libv8_libplatform.a libv8_libbase.a; do
  (
    cd "$OUT/obj"
    rm -f "$DEST/$lib"
    "$LLVM_AR" -M <<MRI
CREATE $DEST/$lib
ADDLIB $OUT/obj/$lib
SAVE
END
MRI
  )
  test -s "$DEST/$lib"
  # A regular archive begins with !<arch>; a thin archive begins with !<thin>.
  magic="$(head -c 8 "$DEST/$lib")"
  if [[ "$magic" != '!<arch>' ]]; then
    echo "Failed to create a self-contained archive: $lib ($magic)" >&2
    exit 1
  fi
done
cp "$CHECKOUT/LICENSE" "$ROOT/app/src/main/assets/licenses/V8-LICENSE"
git -C "$CHECKOUT" rev-parse HEAD > "$DEST/V8_REVISION"
echo "V8 Android ARM64 archives staged at $DEST"
