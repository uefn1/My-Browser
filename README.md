# My-Browser — Independent Android Browser Engine

This project is an experimental browser built without Android WebView or Chromium.

## Current architecture
- NetworkEngine: HTTP/HTTPS document retrieval, redirect handling, gzip decoding, bounded in-memory response cache.
- HtmlEngine: a small purpose-built HTML tokenizer/parser for basic text and block elements.
- EngineView: custom Android Canvas text renderer using StaticLayout.
- MainActivity: address bar, navigation history, background loading.

## Important limitations
This is an early engine prototype, not yet a standards-compliant browser. JavaScript execution, CSS cascade/layout, image decoding, forms, cookies, HTTP/2, HTTP/3, service workers, and broad HTML compatibility are not implemented. HTTPS/TLS is provided by Android's platform URLConnection/TLS implementation; page fetching, parsing, and rendering are independent of Chromium.

The goal is to grow these components incrementally and benchmark them against equivalent pages and network conditions. No claim of being faster than every browser is made without repeatable measurements.

## Build
GitHub Actions builds a debug APK and publishes it as a workflow artifact.
