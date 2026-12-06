# Preserve the project-owned JavaScript interpreter and DOM bridge.
-keep class com.uefn.mybrowser.BrowserScriptEngine { *; }
-keep class com.uefn.mybrowser.BrowserDocument { public *; }
-keep class com.uefn.mybrowser.DomElement { public *; }

-keep interface com.uefn.mybrowser.BrowserNativeBridge { *; }
-keep class app.cash.quickjs.** { *; }
