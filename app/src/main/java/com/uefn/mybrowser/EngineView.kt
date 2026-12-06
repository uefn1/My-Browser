package com.uefn.mybrowser

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.text.style.ClickableSpan
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

class EngineView(context: Context) : LinearLayout(context) {
    private data class TextPart(val value: String, val href: String?, val style: CssStyle)
    private val imageWorker = Executors.newFixedThreadPool(3)
    private var generation = 0
    private val density = resources.displayMetrics.density

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(24))
        setBackgroundColor(Color.WHITE)
    }

    fun show(page: EnginePage, onNavigate: (String) -> Unit) {
        generation++
        val requestGeneration = generation
        removeAllViews()
        addNode(page.body, CssStyle(), page, onNavigate, requestGeneration)
    }

    private fun addNode(node: DomElement, inherited: CssStyle, page: EnginePage,
                        onNavigate: (String) -> Unit, requestGeneration: Int) {
        if (node.tagName in setOf("#text","head","title","script","style","meta","link","noscript")) return
        val style = CssEngine.style(node, page.styles, inherited)
        if (style.displayNone) return
        if (node.tagName == "img") {
            addImage(node, style, page.url, requestGeneration)
            return
        }
        val isBlock = node.tagName in BLOCK_TAGS
        if (isBlock) {
            val parts = mutableListOf<TextPart>()
            node.children.forEach { collectInline(it, style, null, page, parts) }
            val text = parts.joinToString("") { it.value }.trim()
            if (text.isNotEmpty()) addText(parts, style, page.url, onNavigate)
            node.children.filter { it.tagName != "#text" && it.tagName !in INLINE_TAGS && it.tagName !in setOf("img","script","style") }
                .forEach { addNode(it, style, page, onNavigate, requestGeneration) }
            node.children.filter { it.tagName == "img" }.forEach { addNode(it, style, page, onNavigate, requestGeneration) }
        } else {
            node.children.forEach { addNode(it, style, page, onNavigate, requestGeneration) }
        }
    }

    private fun collectInline(node: DomElement, inherited: CssStyle, href: String?, page: EnginePage, out: MutableList<TextPart>) {
        if (node.tagName == "#text") {
            if (node.ownText.isNotEmpty()) out += TextPart(node.ownText, href, inherited)
            return
        }
        if (node.tagName in BLOCK_TAGS || node.tagName in setOf("img","script","style")) return
        if (node.tagName == "br") { out += TextPart("\n", href, inherited); return }
        val style = CssEngine.style(node, page.styles, inherited)
        if (style.displayNone) return
        val nextHref = if (node.tagName == "a") node.getAttribute("href") ?: href else href
        node.children.forEach { collectInline(it, style, nextHref, page, out) }
    }

    private fun addText(parts: List<TextPart>, style: CssStyle, baseUrl: String, onNavigate: (String) -> Unit) {
        val content = SpannableStringBuilder()
        parts.forEach { part ->
            val start = content.length
            content.append(part.value)
            val end = content.length
            if (end <= start) return@forEach
            val p = part.style
            if (p.bold) content.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (p.italic) content.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (p.underline) content.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            p.color?.let { content.setSpan(ForegroundColorSpan(it), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            p.fontSizeSp?.let { content.setSpan(RelativeSizeSpan((it / 16f).coerceIn(0.65f, 2.5f)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if (part.href != null) {
                val target = try { URLResolver.resolve(baseUrl, part.href) } catch (_: Exception) { part.href }
                content.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (target.startsWith("https://",true) || target.startsWith("http://",true)) onNavigate(target)
                    }
                    override fun updateDrawState(ds: TextPaint) { ds.color = Color.rgb(25, 95, 180); ds.isUnderlineText = true }
                }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val view = TextView(context).apply {
            text = content
            textSize = style.fontSizeSp ?: 16f
            setTextColor(style.color ?: Color.rgb(35,39,45))
            setLineSpacing(dp(2).toFloat(), 1f)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
            if (style.bold) setTypeface(typeface, Typeface.BOLD)
            if (style.italic) setTypeface(typeface, Typeface.ITALIC)
            style.align.let {
                gravity = when (it) { "center" -> android.view.Gravity.CENTER_HORIZONTAL; "right" -> android.view.Gravity.RIGHT; "justify" -> android.view.Gravity.FILL; else -> android.view.Gravity.LEFT }
            }
            style.backgroundColor?.let { setBackgroundColor(it) }
            setPadding(dp(style.paddingDp), dp(2), dp(style.paddingDp), dp(2))
        }
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(style.marginTopDp)
            bottomMargin = dp(style.marginBottomDp)
        })
    }

    private fun addImage(node: DomElement, style: CssStyle, baseUrl: String, requestGeneration: Int) {
        val source = node.getAttribute("src") ?: return
        val url = try { URLResolver.resolve(baseUrl, source) } catch (_: Exception) { return }
        if (!url.startsWith("https://",true) && !url.startsWith("http://",true)) return
        val image = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(520)
            contentDescription = node.getAttribute("alt") ?: "Web page image"
            setBackgroundColor(style.backgroundColor ?: Color.TRANSPARENT)
        }
        addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(style.marginTopDp)
            bottomMargin = dp(style.marginBottomDp)
        })
        imageWorker.execute {
            try {
                val bytes = NetworkEngine.fetchImage(url)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
                post {
                    if (requestGeneration == generation) image.setImageBitmap(bitmap)
                }
            } catch (_: Exception) {
                post {
                    if (requestGeneration == generation) {
                        image.setImageDrawable(GradientDrawable().apply {
                            setColor(Color.rgb(245,245,245))
                            setStroke(dp(1), Color.LTGRAY)
                        })
                    }
                }
            }
        }
    }

    private fun dp(value: Float): Int = (value * density + 0.5f).toInt()
    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    override fun onDetachedFromWindow() {
        generation++
        super.onDetachedFromWindow()
    }

    companion object {
        private val BLOCK_TAGS = setOf("body","div","p","section","article","main","header","footer","nav","aside",
            "h1","h2","h3","h4","h5","h6","ul","ol","li","blockquote","pre","table","tr","td","th","form")
        private val INLINE_TAGS = setOf("a","span","b","strong","i","em","u","small","sub","sup","code","label")
    }
}
