# My-Browser — Independent Android Browser Engine

This project deliberately does **not** use Chromium, Android System WebView, GeckoView, Rhino, V8, or another embedded browser/JavaScript engine. The page pipeline and the supported JavaScript subset interpreter are implemented in this repository.

## Engine architecture

| Layer | Implementation |
|---|---|
| Navigation and browser UI | Kotlin / Android Views |
| HTTP retrieval, redirects, cache and cookies | Project-owned `NetworkEngine` |
| TLS and socket primitives | Android Java networking / platform TLS provider (not a browser engine) |
| HTML tokenization and DOM tree | Project-owned `HtmlEngine` and `EngineDom` |
| CSS parsing and style resolution | Project-owned `CssEngine` |
| JavaScript execution | Project-owned JavaScript subset interpreter in `BrowserScriptEngine` |
| Layout, text and raster rendering | Project-owned `EngineView` using Android Canvas / text primitives |

The native Canvas and Android text APIs are rendering primitives; they do not load or render web pages through WebView.

## Current limitations

This is an early independent browser engine, not a standards-compliant replacement for mature browsers. The HTML parser, CSS cascade/layout, DOM and Web APIs are intentionally partial. There is no standards-complete event loop, fetch/XHR, complete event model, CSS Grid/Flexbox, SVG, video/audio, service workers, HTTP/2 or HTTP/3 implementation. Basic asynchronous setTimeout/setInterval scheduling and cancellation are implemented, but browser task/microtask ordering is not. The in-house JavaScript interpreter supports a limited subset (variables, expressions, functions, conditions, arrays/objects and selected DOM access). Repeated scripts reuse a bounded cache of tokenized compiler output to avoid repeated lexical analysis. Repeated side-effect-free expressions enter a guarded tagged-value stack-bytecode tier after a hotness threshold; the tier supports numeric and string constants, booleans, null/undefined, comparisons, logical operand-returning semantics and string concatenation. Simple hot functions with numeric arguments and a single return expression can also compile that expression once and reuse its bytecode across calls. The tier performs conservative constant folding and guarded variable loads, observes return types, and deoptimizes to the interpreter when a value is not numeric or a specialization is no longer valid. This is an experimental optimizing bytecode tier, not native machine-code JIT compilation or V8. it is not ECMAScript-complete and does not implement promises, modules, async/await or a full browser event loop. TLS cryptography and low-level socket behavior are provided by Android's platform libraries; they are not reimplemented.

## Build, verification and releases

GitHub Actions runs a source-level guard to prevent embedded browser and JavaScript runtimes, then builds both debug and minified release APKs. A push to `main` automatically publishes the signed test release APK to a prerelease on GitHub Releases. The release APK is signed with the CI debug key for sideload testing; it is not a production signing identity.

The latest release is available from the repository's [Releases page](https://github.com/uefn1/My-Browser/releases). Successful CI compilation does not replace physical-device compatibility and stability testing.

## Performance

No claim is made that this engine is faster than every browser. Speed must be established with repeatable benchmarks on the same device, page set, network and cache conditions. A small custom pipeline can reduce overhead on simple pages, but current feature coverage is much narrower than Chromium-based browsers.

## Independent engine capabilities

The browser uses its own lightweight HTML, CSS and JavaScript implementation. It is an evolving subset, not a full standards-compliant browser engine. The JavaScript front end caches tokenized script output and promotes repeatedly evaluated numeric expressions (including reads of numeric variables) to a bounded stack-bytecode VM. Unsupported expressions continue through the interpreter. The tagged-value tier has a small IR-to-bytecode lowering pass, conservative numeric constant folding with boolean-tag preservation, guarded environment-owner caches for variable loads, argument-register loads, and a reusable per-thread VM operand stack sized from each program's verified maximum stack depth. Simple hot return-expression functions reuse a compiled expression program and fall back to interpretation when guards fail. This remains a narrow experimental specialization: there is no ARM64 code generation or native machine-code JIT.

- CSS: nested screen-oriented `@media` blocks, common combinators, attribute selectors, structural pseudo-classes, specificity, inherited custom properties with `var()`, inline styles and `!important`.
- JavaScript: variable declarations, functions and arrow callbacks, conditionals, classic and iterable loops, arithmetic and logical expressions, array/object spread literals, `Array.from`, `Object.assign`, common array/string methods, `Math`, `JSON`, and basic DOM selectors, mutation, `classList` and `style` access.
- HTML controls: native text inputs, textareas, checkboxes, radio buttons and buttons, plus basic GET form submission.
- CSS: common text styles, widths, spacing, borders, opacity, inherited font settings and custom properties; this is not a complete layout engine.
- DOM-ready and load listeners registered by synchronous scripts are dispatched after page scripts are processed.

Modern syntax and browser APIs outside this subset are not guaranteed. ECMAScript modules, classes in all forms, promises, async/await, fetch/XHR, SVG, CSS Grid and full Flexbox are not implemented. Basic setTimeout/setInterval and their cancellation functions are available; they do not yet provide a complete browser event loop. The renderer still uses a simplified block/text/image flow, so complex pages such as Google may render incompletely despite successful network loading and compilation. Physical-device testing is required.
