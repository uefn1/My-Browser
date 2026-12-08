package com.uefn.mybrowser

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.net.URLEncoder

class MainActivity : Activity() {
    private lateinit var address: EditText
    private lateinit var webView: WebView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private var currentUrl = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18, 24, 38)
        window.navigationBarColor = Color.BLACK

        val prefs = getSharedPreferences("browser_settings", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6, 6, 6, 6)
            setBackgroundColor(Color.rgb(18, 24, 38))
        }
        address = EditText(this).apply {
            setSingleLine(true)
            textSize = 14f
            hint = "URL or search"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(42, 51, 68))
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(12, 0, 12, 0)
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO ||
                    event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    navigate(text.toString())
                    true
                } else false
            }
        }
        bar.addView(address, LinearLayout.LayoutParams(0, 48, 1f))
        bar.addView(makeButton("Go") { navigate(address.text.toString()) })
        bar.addView(makeButton("↻") { if (currentUrl.isNotBlank()) webView.reload() })
        bar.addView(makeButton("UA") { showUserAgentSettings() })
        root.addView(bar)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))
        status = TextView(this).apply {
            textSize = 11f
            setPadding(10, 4, 10, 4)
            setTextColor(Color.DKGRAY)
            text = "Chromium WebView · Stable channel supplied by Android"
        }
        root.addView(status)

        webView = WebView(this)
        configureWebView(prefs.getString("user_agent", null))
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        webView.loadUrl("https://example.com")
    }

    private fun configureWebView(savedUserAgent: String?) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = true
            userAgentString = savedUserAgent?.takeIf { it.isNotBlank() }
                ?: WebSettings.getDefaultUserAgent(this@MainActivity)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = false

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                currentUrl = url
                address.setText(url)
                progress.visibility = ProgressBar.VISIBLE
                status.text = "Loading · Chromium WebView"
            }

            override fun onPageFinished(view: WebView, url: String) {
                currentUrl = url
                address.setText(url)
                title = view.title ?: "My Browser"
                progress.visibility = ProgressBar.GONE
                status.text = "Ready · " + chromiumVersion()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) ProgressBar.GONE else ProgressBar.VISIBLE
            }
            override fun onReceivedTitle(view: WebView, pageTitle: String?) {
                title = pageTitle ?: "My Browser"
            }
        }
        if (Build.VERSION.SDK_INT >= 26) {
            WebView.setSafeBrowsingEnabled(true)
        }
    }

    private fun chromiumVersion(): String {
        return if (Build.VERSION.SDK_INT >= 26) {
            val pkg = WebView.getCurrentWebViewPackage()
            "WebView " + (pkg?.versionName ?: "system stable")
        } else {
            "Android System WebView"
        }
    }

    private fun showUserAgentSettings() {
        val mobile = WebSettings.getDefaultUserAgent(this)
        val desktop = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome Safari/537.36"
        val choices = arrayOf("Android（標準）", "デスクトップ表示", "カスタム User-Agent")
        AlertDialog.Builder(this)
            .setTitle("User-Agent 設定")
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> saveUserAgent(mobile)
                    1 -> saveUserAgent(desktop)
                    else -> {
                        val input = EditText(this).apply {
                            setSingleLine(false)
                            minLines = 2
                            setText(webView.settings.userAgentString)
                            setSelection(text.length)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("カスタム User-Agent")
                            .setView(input)
                            .setNegativeButton("キャンセル", null)
                            .setPositiveButton("保存") { _, _ ->
                                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                                    saveUserAgent(it)
                                }
                            }.show()
                    }
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun saveUserAgent(value: String) {
        getSharedPreferences("browser_settings", MODE_PRIVATE).edit()
            .putString("user_agent", value).apply()
        webView.settings.userAgentString = value
        status.text = "User-Agent を更新しました"
        if (currentUrl.isNotBlank()) webView.reload()
    }

    private fun makeButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.rgb(18, 24, 38))
        setOnClickListener { action() }
    }

    private fun navigate(raw: String) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val target = when {
            input.startsWith("https://", true) || input.startsWith("http://", true) -> input
            input.contains(" ") || !input.contains(".") ->
                "https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")
            else -> "https://$input"
        }
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(address.windowToken, 0)
        address.setText(target)
        webView.loadUrl(target)
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
        super.onDestroy()
    }
}