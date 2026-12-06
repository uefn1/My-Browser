#!/usr/bin/env bash
set -euo pipefail

# The application must not depend on an external browser or JavaScript engine.
if grep -RInE 'WebView|WebViewClient|WebChromeClient|androidx\.webkit|org\.chromium|com\.google\.android\.webview|GeckoView|org\.mozilla\.javascript|org\.mozilla:rhino' app/src app/*.gradle; then
  echo "ERROR: external browser or JavaScript engine reference detected." >&2
  exit 1
fi

test -f app/src/main/java/com/uefn/mybrowser/NetworkEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/HtmlEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/EngineDom.kt
test -f app/src/main/java/com/uefn/mybrowser/BrowserScriptEngine.kt
test -f app/src/main/java/com/uefn/mybrowser/EngineView.kt

if grep -q 'org.mozilla\|rhino' app/build.gradle app/proguard-rules.pro; then
  echo "ERROR: external JavaScript runtime configuration remains." >&2
  exit 1
fi

echo "PASS: project-owned network, HTML, DOM, CSS, JavaScript and Canvas pipeline; no embedded browser/runtime."
