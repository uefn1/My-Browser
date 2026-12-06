package com.uefn.mybrowser

import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.ScriptableObject

object BrowserScriptEngine {
    private val factory=object:ContextFactory() {
        private val instructions=ThreadLocal<Int>()
        override fun makeContext():Context=super.makeContext().apply {
            optimizationLevel=-1
            instructionObserverThreshold=10_000
            setClassShutter(ClassShutter { className -> className.startsWith("com.uefn.mybrowser.") })
        }
        override fun observeInstructionCount(cx:Context,instructionCount:Int) {
            val total=(instructions.get() ?: 0)+instructionCount
            instructions.set(total)
            if(total>1_000_000 || Thread.currentThread().isInterrupted) throw IllegalStateException("Script execution limit reached")
        }
        fun resetCounter() { instructions.set(0) }
    }
    fun execute(source:String,document:BrowserDocument) {
        if(source.length>500_000) return
        factory.resetCounter()
        factory.call { cx ->
            val scope=cx.initStandardObjects()
            ScriptableObject.putProperty(scope,"document",Context.javaToJS(document,scope))
            ScriptableObject.putProperty(scope,"window",scope)
            cx.evaluateString(scope,source,"page-script",1,null)
            Unit
        }
    }
}
