# Standalone Google V8 integration

This project embeds **V8 only**; it does not import Chromium, Blink, or the Chromium browser UI.

## Build Android ARM64 V8

Install Android SDK/NDK and depot_tools prerequisites, then run:

```bash
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
export ANDROID_NDK_ROOT="$ANDROID_SDK_ROOT/ndk/27.2.12479018"
# Optional: pin an immutable, reviewed V8 commit/tag.
export V8_REVISION="<reviewed-v8-commit-or-tag>"
bash scripts/build-v8-android.sh
```
The script uses Google's depot_tools and V8's GN/Ninja build to produce
v8_monolith, v8_libplatform, and v8_libbase for Android ARM64. Generated
archives and headers are staged under app/src/main/cpp/v8/arm64-v8a.
The large V8 source checkout stays outside the repository. The script copies
the exact V8 license into app/src/main/assets/licenses/V8-LICENSE.

Set V8_REVISION to a reviewed immutable commit for reproducible builds.
The exact checked-out revision is recorded in V8_REVISION.

## Current bridge scope

V8Runtime.isAvailable(), version(), and evaluate() expose the first JNI bridge.
Each evaluate call uses a fresh V8 context. Browser globals (window, document,
DOM events, timers, fetch, storage, and other Web APIs) are not yet connected;
that work must bridge V8 to EngineDom and NetworkEngine.

Until the V8 archives are built and staged, the app continues to compile using
the existing custom JavaScript engine. This staged fallback avoids breaking
existing APK builds during the V8 integration.

## Licensing

V8 is distributed under a BSD-style license. The exact LICENSE from the built
V8 checkout is copied into the app assets for redistribution notices.
