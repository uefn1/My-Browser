package com.uefn.mybrowser

/** Initial JNI bridge to standalone Google V8; browser APIs are added in later stages. */
object V8Runtime {
    private val libraryLoaded = try {
        System.loadLibrary("browserjit")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }
    @JvmStatic fun isAvailable(): Boolean = libraryLoaded && nativeIsAvailable()
    @JvmStatic fun version(): String = if (libraryLoaded) nativeVersion() else "V8 native library unavailable"
    @JvmStatic fun evaluate(source: String): String {
        require(source.length <= MAX_SCRIPT_CHARS) { "Script exceeds the V8 input limit" }
        check(isAvailable()) { version() }
        return nativeEvaluate(source)
    }
    private external fun nativeIsAvailable(): Boolean
    private external fun nativeVersion(): String
    private external fun nativeEvaluate(source: String): String
    private const val MAX_SCRIPT_CHARS = 1_000_000
}
