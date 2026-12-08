#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "\${BASH_SOURCE[0]}")/.." && pwd)"
WORK="\${V8_WORK_DIR:-$ROOT/.v8-build}"
DEPOT_TOOLS="$WORK/depot_tools"
CHECKOUT="$WORK/v8"
OUT="$CHECKOUT/out.gn/android.arm64.release"
ANDROID_SDK_ROOT="\${ANDROID_SDK_ROOT:-\${ANDROID_HOME:-}}"
NDK_ROOT="\${ANDROID_NDK_ROOT:-}"
if [[ -z "$ANDROID_SDK_ROOT" ]]; then echo "Set ANDROID_SDK_ROOT (or ANDROID_HOME)" >&2; exit 2; fi
if [[ -z "$NDK_ROOT" ]]; then NDK_ROOT="$(find "$ANDROID_SDK_ROOT/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"; fi
if [[ -z "$NDK_ROOT" || ! -d "$NDK_ROOT" ]]; then echo "Android NDK not found" >&2; exit 2; fi
mkdir -p "$WORK"
if [[ ! -d "$DEPOT_TOOLS/.git" ]]; then git clone https://chromium.googlesource.com/chromium/tools/depot_tools.git "$DEPOT_TOOLS"; fi
export PATH="$DEPOT_TOOLS:$PATH"
export DEPOT_TOOLS_UPDATE=0
if [[ ! -d "$CHECKOUT/.git" ]]; then cd "$WORK"; fetch --nohooks v8; fi
cd "$CHECKOUT"
if [[ -n "\${V8_REVISION:-}" ]]; then git checkout "$V8_REVISION"; fi
printf 'Building V8 revision: '; git rev-parse HEAD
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
android_ndk_root = \"$NDK_ROOT\"
"
ninja -C "$OUT" v8_monolith v8_libplatform v8_libbase
DEST="$ROOT/app/src/main/cpp/v8/arm64-v8a"
mkdir -p "$DEST/include" "$ROOT/app/src/main/assets/licenses"
cp -a "$CHECKOUT/include/." "$DEST/include/"
cp "$OUT/obj/libv8_monolith.a" "$OUT/obj/libv8_libplatform.a" "$OUT/obj/libv8_libbase.a" "$DEST/"
cp "$CHECKOUT/LICENSE" "$ROOT/app/src/main/assets/licenses/V8-LICENSE"
git -C "$CHECKOUT" rev-parse HEAD > "$DEST/V8_REVISION"
echo "V8 Android ARM64 archives staged at $DEST"
