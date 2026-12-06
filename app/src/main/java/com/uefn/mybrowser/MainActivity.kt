package com.uefn.mybrowser

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.net.URLEncoder
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var address: EditText
    private lateinit var pageView: EngineView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private val worker = Executors.newFixedThreadPool(3)
    private val history = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18, 24, 38)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(6, 6, 6, 6); setBackgroundColor(Color.rgb(18,24,38)) }
        address = EditText(this).apply {
            singleLine = true; textSize = 14f; hint = "URL or search"; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(42,51,68)); imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) { navigate(text.toString()); true } else false
            }
        }
        bar.addView(address, LinearLayout.LayoutParams(0, 48, 1f))
        bar.addView(button("Go") { navigate(address.text.toString()) })
        bar.addView(button("↻") { address.text.toString().takeIf { it.isNotBlank() }?.let { navigate(it, false) } })
        root.addView(bar)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))
        status = TextView(this).apply { text = "Independent rendering engine"; textSize = 11f; setPadding(10, 3, 10, 3); setTextColor(Color.DKGRAY) }
        root.addView(status)
        scroll = ScrollView(this)
        pageView = EngineView(this)
        scroll.addView(pageView)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        navigate("https://example.com")
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(18,24,38)); setOnClickListener { action() }
    }

    private fun navigate(raw: String, addHistory: Boolean = true) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val target = when {
            input.startsWith("https://", true) || input.startsWith("http://", true) -> input
            input.contains(" ") || !input.contains(".") -> "https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")
            else -> "https://$input"
        }
        if (addHistory) history.addLast(address.text.toString())
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        status.text = "Loading with independent engine…"
        worker.execute {
            try {
                val document = NetworkEngine.load(target)
                runOnUiThread {
                    address.setText(document.url)
                    title = document.title
                    pageView.show(document)
                    scroll.scrollTo(0, 0)
                    status.text = "Loaded · custom HTTP fetch + HTML parser + Canvas renderer"
                }
            } catch (error: Exception) {
                runOnUiThread { status.text = "Load failed: ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}" }
            }
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if (history.isNotEmpty()) navigate(history.removeLast(), false) else super.onBackPressed()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
