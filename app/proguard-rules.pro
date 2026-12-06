# Keep the standalone JavaScript runtime and DOM bridge exposed to page scripts.
-keep class org.mozilla.javascript.** { *; }
-keep class com.uefn.mybrowser.BrowserDocument { public *; }
-keep class com.uefn.mybrowser.DomElement { public *; }
