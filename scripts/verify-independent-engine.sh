#!/usr/bin/env bash
set -euo pipefail

# Guard application source and Gradle declarations, not documentation.
if grep -RInE '(^|[^[:alnum:]_])(WebView|WebViewClient|WebChromeClient)([^[:alnum:]_]|$)|androidx\\.webkit|org\\.chromium|com\\.google\\.android\\.webview|GeckoView' app/src app/*.gradle; then
  echo "ERROR: embedded browser engine reference detected; this project must remain Chromium/WebView-free." >&2
  exit 1
fi

test -f app/src/main/java/com/uefn/mybrowser/NetworkEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/HtmlEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/EngineDom.kt
test -f app/src/main/java/com/uefn/mybrowser/BrowserScriptEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/EngineView.kt

if ! grep -q "org.mozilla:rhino" app/build.gradle; then
  echo "ERROR: expected independent Rhino JavaScript runtime dependency is missing." >&2
  exit 1
fi

echo "PASS: app uses the repository-owned browser pipeline; no Chromium/WebView engine reference found."
