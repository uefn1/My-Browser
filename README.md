# My-Browser — Independent Android Browser Prototype

This experimental browser does **not** embed Android WebView and does not use Chromium as its page engine.

## Implemented components

- **NetworkEngine** — HTTP/HTTPS retrieval, redirect handling, gzip decoding, java.net cookie management, bounded in-memory response cache, resource size limits.
- **HtmlEngine** — purpose-built HTML tokenizer/parser for a subset of HTML elements, attributes, comments, raw script/style blocks and common character entities.
- **EngineDom / CssEngine** — a small mutable DOM tree, basic DOM queries and text/HTML mutation, tag/class/id selectors, and a limited set of CSS text, color, spacing and display properties.
- **BrowserScriptEngine** — embedded Rhino JavaScript runtime with an instruction budget and Java class visibility restricted to the app's DOM bridge classes.
- **EngineView** — custom Android Canvas renderer with block layout, text shaping/wrapping, link hit-testing and asynchronously fetched raster images.

## Current limits

This is an early-stage engine, not a standards-compliant replacement for a modern browser. CSS cascade/layout is deliberately partial. JavaScript has a small DOM bridge but no browser event loop, timers, fetch, XMLHttpRequest, full event model, or complete Web API. Forms, tables, SVG, video/audio, fonts, responsive layout, advanced selectors, CSS Grid/Flexbox, service workers, HTTP/2/3 tuning and robust HTML error recovery are not implemented. TLS and sockets use Android's Java networking/TLS platform, while parsing, DOM, script execution and page rendering are separate from Chromium.

HTTP is enabled because this is a browser prototype; plain HTTP traffic is not encrypted. Prefer HTTPS for sensitive sites.

## Build

GitHub Actions builds a debug APK and publishes it as the MyBrowser-debug-apk workflow artifact. The APK is a prototype build and has not yet been validated on a physical Android device.

## Performance

No “faster than every browser” claim is made. Meaningful speed comparisons require repeatable tests across identical devices, pages, network conditions and cache states. The current implementation prioritizes a small independently implemented pipeline; compatibility and performance still need substantial work.
