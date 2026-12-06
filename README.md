# My-Browser — Independent Android Browser Engine

This project deliberately does **not** use Chromium, Android System WebView, GeckoView, or another embedded browser engine. The page pipeline is implemented in this repository.

## Engine architecture

| Layer | Implementation |
|---|---|
| Navigation and browser UI | Kotlin / Android Views |
| HTTP retrieval, redirects, cache and cookies | Project-owned `NetworkEngine` |
| TLS and socket primitives | Android Java networking / platform TLS provider (not a browser engine) |
| HTML tokenization and DOM tree | Project-owned `HtmlEngine` and `EngineDom` |
| CSS parsing and style resolution | Project-owned `CssEngine` |
| JavaScript execution | Project-owned JavaScript subset interpreter in `BrowserScriptEngine` (no Rhino, V8, or embedded browser runtime) |
| Layout, text and raster rendering | Project-owned `EngineView` using Android Canvas / text primitives |

The native Canvas and Android text APIs are rendering primitives; they do not load or render web pages through WebView.

## Current limitations

This is an early independent browser engine, not a standards-compliant replacement for mature browsers. The HTML parser, CSS cascade/layout, DOM and Web APIs are intentionally partial. There is no full event loop, timers, fetch/XHR, complete event model, CSS Grid/Flexbox, SVG, video/audio, service workers, HTTP/2 or HTTP/3 implementation. The in-house JavaScript interpreter supports a limited subset (variables, expressions, functions, conditions, arrays/objects and selected DOM access); it is not yet ECMAScript-complete and does not implement promises, modules, async/await or a full browser event loop. TLS cryptography and low-level socket behavior are provided by Android's platform libraries; they are not reimplemented.

## Build and verification

GitHub Actions runs a source-level guard that fails if Android WebView, Chromium, or another embedded browser engine is introduced into the app source/dependencies, then builds a debug APK and publishes it as the `MyBrowser-debug-apk` artifact.

The APK still requires successful CI and physical-device testing before it can be considered installable and stable.

## Performance

No claim is made that this engine is faster than every browser. Speed must be established with repeatable benchmarks on the same device, page set, network and cache conditions. A small custom pipeline can reduce overhead on simple pages, but the current feature coverage is much narrower than Chromium-based browsers.
