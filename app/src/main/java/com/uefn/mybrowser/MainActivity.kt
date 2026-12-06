package com.uefn.mybrowser

import android.app.Activity
import android.app.AlertDialog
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
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {
    private lateinit var address: EditText
    private lateinit var pageView: EngineView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private val worker = Executors.newFixedThreadPool(4)
    private val navigationId = AtomicInteger(0)
    private val history = ArrayDeque<String>()
    private var currentUrl = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18,24,38)
        window.navigationBarColor = Color.BLACK
        NetworkEngine.setUserAgent(getSharedPreferences("browser_settings",MODE_PRIVATE)
            .getString("user_agent",NetworkEngine.getUserAgent()) ?: NetworkEngine.getUserAgent())
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar = LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL
            setPadding(6,6,6,6); setBackgroundColor(Color.rgb(18,24,38))
        }
        address = EditText(this).apply {
            setSingleLine(true); textSize=14f; hint="URL or search"
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(42,51,68)); imeOptions=EditorInfo.IME_ACTION_GO
            setPadding(12,0,12,0)
            setOnEditorActionListener { _, action, event ->
                if(action==EditorInfo.IME_ACTION_GO || event?.keyCode==KeyEvent.KEYCODE_ENTER) {
                    navigate(this.text.toString()); true
                } else false
            }
        }
        bar.addView(address,LinearLayout.LayoutParams(0,48,1f))
        bar.addView(makeButton("Go") { navigate(address.text.toString()) })
        bar.addView(makeButton("↻") { if(currentUrl.isNotBlank()) navigate(currentUrl,false) })
        bar.addView(makeButton("UA") { showUserAgentSettings() })
        root.addView(bar)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=100; progress=0 }
        root.addView(progress,LinearLayout.LayoutParams(-1,3))
        status=TextView(this).apply {
            text="Independent engine · HTTP + DOM + CSS + JavaScript + Canvas"
            textSize=11f; setPadding(10,4,10,4); setTextColor(Color.DKGRAY)
        }
        root.addView(status)
        scroll=ScrollView(this).apply {
            isFillViewport=true
            isVerticalScrollBarEnabled=true
            overScrollMode=ScrollView.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding=false
        }
        pageView=EngineView(this)
        scroll.addView(pageView,ScrollView.LayoutParams(-1,-2))
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        navigate("https://example.com",false)
    }

    private fun showUserAgentSettings() {
        val mobile="Mozilla/5.0 (Linux; Android 12; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        val desktop="Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val choices=arrayOf("Android Chrome（モバイル）","Chrome（デスクトップ）","カスタム User-Agent")
        AlertDialog.Builder(this)
            .setTitle("User-Agent 設定")
            .setItems(choices) { _, which ->
                when(which) {
                    0 -> saveUserAgent(mobile)
                    1 -> saveUserAgent(desktop)
                    else -> {
                        val input=EditText(this).apply {
                            setSingleLine(false)
                            minLines=2
                            setText(NetworkEngine.getUserAgent())
                            setSelection(text.length)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("カスタム User-Agent")
                            .setView(input)
                            .setNegativeButton("キャンセル",null)
                            .setPositiveButton("保存") { _, _ ->
                                val value=input.text.toString().trim()
                                if(value.isNotEmpty()) saveUserAgent(value)
                            }
                            .show()
                    }
                }
            }
            .setNegativeButton("閉じる",null)
            .show()
    }

    private fun saveUserAgent(value:String) {
        NetworkEngine.setUserAgent(value)
        getSharedPreferences("browser_settings",MODE_PRIVATE).edit().putString("user_agent",value).apply()
        status.text="User-Agent を更新しました。次回のページ読み込みから適用されます"
    }

    private fun makeButton(label:String,action:()->Unit)=Button(this).apply {
        text=label; isAllCaps=false; textSize=13f; setTextColor(Color.WHITE)
        setBackgroundColor(Color.rgb(18,24,38)); setOnClickListener { action() }
    }

    private fun navigate(raw:String,addHistory:Boolean=true) {
        val input=raw.trim()
        if(input.isEmpty()) return
        val target=when {
            input.startsWith("https://",true)||input.startsWith("http://",true)->input
            input.contains(" ")||!input.contains(".")->"https://www.google.com/search?q="+URLEncoder.encode(input,"UTF-8")
            else->"https://"+input
        }
        if(addHistory && currentUrl.isNotBlank()) history.addLast(currentUrl)
        val id=navigationId.incrementAndGet()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken,0)
        address.setText(target)
        status.text="Loading with independent engine…"
        progress.visibility=ProgressBar.VISIBLE
        worker.execute {
            try {
                val page=NetworkEngine.load(target)
                runOnUiThread {
                    if(id!=navigationId.get() || isFinishing) return@runOnUiThread
                    currentUrl=page.url
                    address.setText(page.url)
                    title=page.title
                    pageView.show(page) { link -> navigate(link) }
                    scroll.scrollTo(0,0)
                    status.text="Rendered · custom network / HTML / DOM / CSS / JS pipeline"
                    progress.visibility=ProgressBar.GONE
                }
            } catch(error:Exception) {
                runOnUiThread {
                    if(id!=navigationId.get() || isFinishing) return@runOnUiThread
                    status.text="Load failed: "+error.javaClass.simpleName+": "+(error.message ?: "unknown error")
                    progress.visibility=ProgressBar.GONE
                }
            }
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if(history.isNotEmpty()) navigate(history.removeLast(),false) else super.onBackPressed()
    }

    override fun onDestroy() {
        navigationId.incrementAndGet()
        if (::pageView.isInitialized) pageView.shutdown()
        worker.shutdownNow()
        super.onDestroy()
    }
}
