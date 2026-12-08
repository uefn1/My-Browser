#!/usr/bin/env bash
set -euo pipefail
MAIN="app/src/main/java/com/uefn/mybrowser/MainActivity.kt"
test -f "$MAIN"
grep -q 'import android.webkit.WebView' "$MAIN"
grep -q 'WebView(this)' "$MAIN"
grep -q 'WebView.setSafeBrowsingEnabled(true)' "$MAIN"
grep -q 'WebSettings.getDefaultUserAgent' "$MAIN"
if grep -q 'externalNativeBuild' app/build.gradle; then
  echo "ERROR: native V8/independent-engine build is still enabled." >&2
  exit 1
fi
echo "PASS: Android System WebView (Chromium) is the active page engine."
