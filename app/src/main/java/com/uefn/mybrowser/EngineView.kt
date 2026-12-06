package com.uefn.mybrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable
import java.net.URLEncoder
import java.util.IdentityHashMap
import java.util.concurrent.Executors

class EngineView(context: Context) : ViewGroup(context) {
    private data class TextPart(val value:String,val href:String?,val style:CssStyle)
    private sealed class SourceItem
    private data class TextSource(val parts:List<TextPart>,val style:CssStyle):SourceItem()
    private data class ImageSource(val url:String,val alt:String,val style:CssStyle,var bitmap:Bitmap?=null):SourceItem()
    private data class ControlSource(val element:DomElement,val view:View,val style:CssStyle):SourceItem()
    private sealed class LayoutItem
    private data class TextLayout(val text:CharSequence,val layout:StaticLayout,val left:Float,val top:Float,
        val background:Int?,val backgroundRect:RectF):LayoutItem()
    private data class ImageLayout(val source:ImageSource,val rect:RectF):LayoutItem()
    private data class ControlLayout(val source:ControlSource,val rect:RectF):LayoutItem()

    private val density=resources.displayMetrics.density
    private val scaledDensity=resources.displayMetrics.scaledDensity
    private val imageWorker=Executors.newFixedThreadPool(3)
    private val backgroundPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val imagePlaceholderPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(244,245,247) }
    private val sourceItems=mutableListOf<SourceItem>()
    private var layoutItems:List<LayoutItem> = emptyList()
    private var pageUrl=""
    private var navigate:(String)->Unit = {}
    private var generation=0
    private var contentHeight=0
    private var currentPage:EnginePage?=null
    private val controlValues=IdentityHashMap<DomElement,String>()

    init { setBackgroundColor(Color.WHITE); isClickable=true; setWillNotDraw(false) }

    fun show(page:EnginePage,onNavigate:(String)->Unit) {
        generation++
        removeAllViews()
        currentPage=page
        controlValues.clear()
        sourceItems.clear()
        layoutItems= emptyList()
        pageUrl=page.baseUrl
        navigate=onNavigate
        val bodyStyle=CssEngine.style(page.body,page.styles)
        setBackgroundColor(bodyStyle.backgroundColor?.let { applyOpacity(it, bodyStyle.opacity) } ?: Color.WHITE)
        setPadding(dp(8),dp(8),dp(8),dp(16))
        addNode(page.body,CssStyle(),page,generation,null)
        requestLayout()
        invalidate()
    }

    private fun addNode(node:DomElement,inherited:CssStyle,page:EnginePage,requestGeneration:Int,linkHref:String?) {
        if(node.tagName in setOf("#text","head","title","script","style","meta","link","noscript")) return
        val style=CssEngine.style(node,page.styles,inherited)
        if(style.displayNone || style.visibilityHidden) return
        if(node.tagName in CONTROL_TAGS) { addControl(node,style,page); return }
        if(node.tagName=="img") { addImage(node,style,page.baseUrl,requestGeneration,linkHref); return }
        val href=if(node.tagName=="a") node.getAttribute("href") ?: linkHref else linkHref
        if(isBlockElement(node,style)) {
            val parts=mutableListOf<TextPart>()
            if(node.tagName=="li") parts += TextPart("• ",null,style)
            node.children.forEach { collectInline(it,style,href,page,parts) }
            if(parts.any { it.value.isNotBlank() }) sourceItems += TextSource(parts,style)
            node.children.forEach { child ->
                val childStyle=CssEngine.style(child,page.styles,style)
                when {
                    child.tagName in CONTROL_TAGS -> addNode(child,style,page,requestGeneration,href)
                    child.tagName=="img" -> addNode(child,style,page,requestGeneration,href)
                    isBlockElement(child,childStyle) -> addNode(child,style,page,requestGeneration,href)
                    child.tagName in setOf("script","style","meta","link","noscript") -> Unit
                    else -> collectInlineImages(child,style,href,page,requestGeneration)
                }
            }
        } else {
            node.children.forEach { addNode(it,style,page,requestGeneration,href) }
        }
    }

    private fun isBlockElement(node:DomElement,style:CssStyle):Boolean = when(style.display) {
        "none","inline","inline-block","inline-flex","inline-grid","contents" -> false
        null -> node.tagName in BLOCK_TAGS
        else -> true
    }

    private fun collectInline(node:DomElement,inherited:CssStyle,href:String?,page:EnginePage,out:MutableList<TextPart>) {
        if(node.tagName=="#text") { if(node.ownText.isNotEmpty()) out += TextPart(node.ownText,href,inherited); return }
        val style=CssEngine.style(node,page.styles,inherited)
        if(style.displayNone || style.visibilityHidden || isBlockElement(node,style)) return
        if(node.tagName in CONTROL_TAGS || node.tagName in setOf("img","script","style")) return
        if(node.tagName=="br") { out += TextPart("\n",href,style); return }
        val next=if(node.tagName=="a") node.getAttribute("href") ?: href else href
        node.children.forEach { collectInline(it,style,next,page,out) }
    }

    private fun collectInlineImages(node:DomElement,inherited:CssStyle,href:String?,page:EnginePage,requestGeneration:Int) {
        if(node.tagName in CONTROL_TAGS) { addControl(node,CssEngine.style(node,page.styles,inherited),page); return }
        if(node.tagName=="img") { addImage(node,CssEngine.style(node,page.styles,inherited),page.baseUrl,requestGeneration,href); return }
        val style=CssEngine.style(node,page.styles,inherited)
        if(style.displayNone || style.visibilityHidden || isBlockElement(node,style)) return
        if(node.tagName in CONTROL_TAGS || node.tagName in setOf("script","style")) return
        val next=if(node.tagName=="a") node.getAttribute("href") ?: href else href
        node.children.forEach { collectInlineImages(it,style,next,page,requestGeneration) }
    }

    private fun addControl(node:DomElement,style:CssStyle,page:EnginePage) {
        val type=node.getAttribute("type").orEmpty().lowercase()
        if(type=="hidden") return
        val label=node.getAttribute("value") ?: node.getTextContent().trim()
        val view:View = when {
            node.tagName=="button" || type in setOf("submit","button","reset","image") ->
                Button(context).apply { text=label.ifBlank { "Submit" }; isAllCaps=false; textSize=14f }
            type=="checkbox" -> CheckBox(context).apply { text=node.getAttribute("aria-label") ?: node.getTextContent().trim(); isChecked=node.hasAttribute("checked") }
            type=="radio" -> RadioButton(context).apply { text=node.getAttribute("aria-label") ?: node.getTextContent().trim(); isChecked=node.hasAttribute("checked") }
            else -> EditText(context).apply {
                hint=node.getAttribute("placeholder").orEmpty()
                setText(node.getAttribute("value") ?: if(node.tagName=="textarea") node.getTextContent() else "")
                textSize=16f
                setSingleLine(node.tagName!="textarea")
                inputType=when(type) {
                    "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else -> InputType.TYPE_CLASS_TEXT
                }
                val inset=if(style.paddingDp>0f) dp(style.paddingDp) else dp(12)
                setPadding(inset,dp(8),inset,dp(8))
            }
        }
        if(view is android.widget.TextView) view.setTextColor(style.color ?: Color.rgb(32,33,36))
        if(style.backgroundColor!=null || style.borderWidthDp>0f || style.borderRadiusDp>0f) {
            val drawable=GradientDrawable()
            drawable.setColor(style.backgroundColor ?: Color.WHITE)
            if(style.borderWidthDp>0f) drawable.setStroke(dp(style.borderWidthDp).coerceAtLeast(1),style.borderColor ?: Color.LTGRAY)
            drawable.cornerRadius=dp(style.borderRadiusDp).toFloat()
            view.background=drawable
        }
        view.alpha=style.opacity.coerceIn(0f,1f)
        if(view is EditText) {
            controlValues[node]=view.text.toString()
            view.addTextChangedListener(object:TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {
                    controlValues[node]=s?.toString().orEmpty()
                    BrowserScriptEngine.dispatchEvent(page.document,node,"input")
                }
                override fun afterTextChanged(s:Editable?) {}
            })
            view.setOnEditorActionListener { _, action, _ ->
                if(action==EditorInfo.IME_ACTION_SEARCH || action==EditorInfo.IME_ACTION_GO || action==EditorInfo.IME_ACTION_DONE) {
                    BrowserScriptEngine.dispatchEvent(page.document,node,"change")
                    submitForm(node)
                    true
                } else false
            }
        }
        view.setOnClickListener {
            BrowserScriptEngine.dispatchEvent(page.document,node,"click")
            if(type=="submit" || (node.tagName=="button" && type!="button" && type!="reset")) submitForm(node)
        }
        if(view is android.widget.CompoundButton) {
            view.setOnCheckedChangeListener { _, checked ->
                if(checked) node.setAttribute("checked","") else node.removeAttribute("checked")
                BrowserScriptEngine.dispatchEvent(page.document,node,"change")
            }
        }
        addView(view,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
        sourceItems += ControlSource(node,view,style)
    }

    private fun submitForm(control:DomElement) {
        val page=currentPage ?: return
        var form:DomElement?=control
        while(form!=null && form.tagName!="form") form=form.parentElement
        if(form==null) {
            val value=controlValues[control].orEmpty()
            if(value.isNotBlank()) navigate("https://www.google.com/search?q="+URLEncoder.encode(value,"UTF-8"))
            return
        }
        if(!BrowserScriptEngine.dispatchEvent(page.document,form,"submit")) return
        val action=try { URLResolver.resolve(page.baseUrl,form.getAttribute("action") ?: page.baseUrl) } catch(_:Exception) { page.baseUrl }
        val fields=form.descendants().filter { it.tagName in setOf("input","textarea","select") }.mapNotNull { field ->
            val name=field.getAttribute("name").orEmpty()
            val type=field.getAttribute("type").orEmpty().lowercase()
            if(name.isBlank() || field.hasAttribute("disabled") || (type in setOf("checkbox","radio") && !field.hasAttribute("checked"))) null
            else name to (controlValues[field] ?: field.getAttribute("value").orEmpty())
        }.toList()
        val query=fields.joinToString("&") { URLEncoder.encode(it.first,"UTF-8")+"="+URLEncoder.encode(it.second,"UTF-8") }
        val target=if(form.getAttribute("method").orEmpty().lowercase()!="post") {
            if(query.isBlank()) action else action+(if(action.contains("?")) "&" else "?")+query
        } else action
        navigate(target)
    }

    private fun addImage(node:DomElement,style:CssStyle,baseUrl:String,requestGeneration:Int,href:String?) {
        val src=node.getAttribute("src") ?: return
        val url=try { URLResolver.resolve(baseUrl,src) } catch(_:Exception) { return }
        if(!url.startsWith("https://",true) && !url.startsWith("http://",true)) return
        val item=ImageSource(url,node.getAttribute("alt") ?: "Web page image",style)
        sourceItems += item
        imageWorker.execute {
            try {
                val bytes=NetworkEngine.fetchImage(url)
                val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@execute
                post {
                    if(requestGeneration==generation) { item.bitmap=bitmap; requestLayout(); invalidate() }
                }
            } catch(_:Exception) { }
        }
    }

    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        val width=MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val contentWidth=(width-paddingLeft-paddingRight).coerceAtLeast(1)
        var y=paddingTop.toFloat()
        val result=mutableListOf<LayoutItem>()
        sourceItems.forEach { item ->
            when(item) {
                is TextSource -> {
                    val style=item.style
                    val marginTop=dp(style.marginTopDp).toFloat()
                    val marginBottom=dp(style.marginBottomDp).toFloat()
                    val marginLeft=dp(style.marginLeftDp)
                    val marginRight=dp(style.marginRightDp)
                    val padTop=dp(style.paddingDp)
                    val padLeft=dp(style.paddingLeftDp)
                    val padRight=dp(style.paddingRightDp)
                    val availableWidth=(contentWidth-marginLeft-marginRight).coerceAtLeast(1)
                    val requestedWidth=style.widthDp?.let { dp(it) }
                        ?: style.widthPercent?.let { (availableWidth*it/100f).toInt() }
                        ?: availableWidth
                    val blockWidth=requestedWidth.coerceIn(1,availableWidth)
                        .coerceAtMost(style.maxWidthDp?.let { dp(it) } ?: availableWidth)
                    val layoutWidth=(blockWidth-padLeft-padRight).coerceAtLeast(1)
                    val text=buildText(item.parts,style.fontSizeSp ?: 16f)
                    if(text.isNotEmpty()) {
                        val paint=TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            color=applyOpacity(style.color ?: Color.rgb(35,39,45),style.opacity)
                            textSize=(style.fontSizeSp ?: 16f)*scaledDensity
                            typeface=Typeface.create(item.style.fontFamily ?: "sans-serif",when {
                                style.bold && style.italic -> Typeface.BOLD_ITALIC
                                style.bold -> Typeface.BOLD
                                style.italic -> Typeface.ITALIC
                                else -> Typeface.NORMAL
                            })
                        }
                        val alignment=when(style.align) {
                            "center" -> Layout.Alignment.ALIGN_CENTER
                            "right" -> Layout.Alignment.ALIGN_OPPOSITE
                            else -> Layout.Alignment.ALIGN_NORMAL
                        }
                        val layout=StaticLayout.Builder.obtain(text,0,text.length,paint,layoutWidth)
                            .setAlignment(alignment).setIncludePad(false).setLineSpacing(dp(2).toFloat(),(style.lineHeight ?: 1f).coerceIn(0.75f,2.5f)).build()
                        y+=marginTop
                        val blockLeft=paddingLeft+marginLeft+
                            if(style.align=="center" || style.justifyContent=="center") ((availableWidth-blockWidth)/2f) else 0f
                        val top=y+padTop
                        val left=blockLeft+padLeft
                        val rect=RectF(blockLeft,y,blockLeft+blockWidth,y+layout.height+padTop*2)
                        result += TextLayout(text,layout,left,top,style.backgroundColor?.let { applyOpacity(it,style.opacity) },rect)
                        y+=layout.height+padTop*2+marginBottom
                    }
                }
                is ControlSource -> {
                    val style=item.style
                    val defaultWidth=if(item.view is Button || item.view is CheckBox || item.view is RadioButton) dp(150) else minOf(contentWidth,dp(420))
                    val requested=style.widthDp?.let { dp(it) }
                        ?: style.widthPercent?.let { (contentWidth*it/100f).toInt() }
                        ?: defaultWidth
                    val limit=style.maxWidthDp?.let { dp(it) } ?: contentWidth
                    val w=requested.coerceIn(1,contentWidth).coerceAtMost(limit.coerceAtLeast(1))
                    val h=style.heightDp?.let { dp(it) } ?: if(item.view is EditText) dp(48) else dp(44)
                    y+=dp(style.marginTopDp).toFloat()
                    val horizontal=dp(style.marginLeftDp)
                    val available=(contentWidth-horizontal-dp(style.marginRightDp)).coerceAtLeast(1)
                    val actualWidth=w.coerceAtMost(available)
                    val left=paddingLeft+horizontal+if(style.align=="center" || style.alignItems=="center" || style.justifyContent=="center") ((available-actualWidth)/2f) else 0f
                    val rect=RectF(left,y,left+actualWidth,y+h)
                    result += ControlLayout(item,rect)
                    item.view.measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY))
                    y+=h+dp(style.marginBottomDp)
                }
                is ImageSource -> {
                    val marginTop=dp(item.style.marginTopDp).toFloat()
                    val marginBottom=dp(item.style.marginBottomDp).toFloat()
                    y+=marginTop
                    val bitmap=item.bitmap
                    val horizontal=dp(item.style.marginLeftDp)
                    val available=(contentWidth-horizontal-dp(item.style.marginRightDp)).coerceAtLeast(1)
                    val maxWidth=(item.style.widthDp?.let { dp(it) }
                        ?: item.style.widthPercent?.let { (available*it/100f).toInt() }
                        ?: available).coerceIn(1,available).toFloat()
                    val maxHeight=item.style.heightDp?.let { dp(it).toFloat() } ?: dp(600).toFloat()
                    val w:Float
                    val h:Float
                    if(bitmap==null || bitmap.width<=0 || bitmap.height<=0) { w=maxWidth; h=dp(110).toFloat() }
                    else {
                        val factor=minOf(1f,maxWidth/bitmap.width.toFloat(),maxHeight/bitmap.height.toFloat())
                        w=bitmap.width*factor; h=bitmap.height*factor
                    }
                    val left=paddingLeft+horizontal+if(item.style.align=="center") ((available-w)/2f) else 0f
                    result += ImageLayout(item,RectF(left,y,left+w,y+h))
                    y+=h+marginBottom
                }
            }
        }
        contentHeight=(y+paddingBottom).toInt().coerceAtLeast(paddingTop+paddingBottom)
        layoutItems=result
        setMeasuredDimension(width,resolveSize(contentHeight,heightMeasureSpec))
    }

    override fun onLayout(changed:Boolean,left:Int,top:Int,right:Int,bottom:Int) {
        layoutItems.filterIsInstance<ControlLayout>().forEach { item ->
            val r=item.rect
            item.source.view.layout(r.left.toInt(),r.top.toInt(),r.right.toInt(),r.bottom.toInt())
        }
    }

    private fun buildText(parts:List<TextPart>,baseFontSize:Float):SpannableStringBuilder {
        val out=SpannableStringBuilder()
        parts.forEach { part ->
            val start=out.length
            out.append(part.value)
            val end=out.length
            if(end<=start) return@forEach
            val style=part.style
            if(style.bold) out.setSpan(StyleSpan(Typeface.BOLD),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if(style.italic) out.setSpan(StyleSpan(Typeface.ITALIC),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if(style.underline) out.setSpan(UnderlineSpan(),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            style.color?.let { out.setSpan(ForegroundColorSpan(it),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            style.fontSizeSp?.let { size -> if(kotlin.math.abs(size-baseFontSize)>0.5f) out.setSpan(RelativeSizeSpan((size/baseFontSize).coerceIn(0.65f,2.5f)),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if(part.href!=null) {
                val target=try { URLResolver.resolve(pageUrl,part.href) } catch(_:Exception) { part.href }
                out.setSpan(object:ClickableSpan() {
                    override fun onClick(widget:View) { if(target.startsWith("https://",true)||target.startsWith("http://",true)) navigate(target) }
                    override fun updateDrawState(ds:TextPaint) { ds.color=Color.rgb(25,95,180); ds.isUnderlineText=true }
                },start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return out
    }

    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        layoutItems.forEach { item ->
            when(item) {
                is TextLayout -> {
                    item.background?.let { color -> backgroundPaint.color=color; canvas.drawRect(item.backgroundRect,backgroundPaint) }
                    canvas.save(); canvas.translate(item.left,item.top); item.layout.draw(canvas); canvas.restore()
                }
                is ImageLayout -> {
                    val bitmap=item.source.bitmap
                    if(bitmap==null) {
                        canvas.drawRoundRect(item.rect,dp(4).toFloat(),dp(4).toFloat(),imagePlaceholderPaint)
                    } else {
                        backgroundPaint.alpha=(item.source.style.opacity*255).toInt().coerceIn(0,255); canvas.drawBitmap(bitmap,null,item.rect,backgroundPaint); backgroundPaint.alpha=255
                    }
                }
                is ControlLayout -> Unit
            }
        }
    }

    override fun onTouchEvent(event:MotionEvent):Boolean {
        if(event.action==MotionEvent.ACTION_UP) {
            layoutItems.filterIsInstance<TextLayout>().forEach { item ->
                val localY=event.y-item.top
                val localX=event.x-item.left
                if(localY>=0 && localY<item.layout.height && localX>=0 && localX<item.layout.width) {
                    val line=item.layout.getLineForVertical(localY.toInt().coerceIn(0,item.layout.height-1))
                    val offset=item.layout.getOffsetForHorizontal(line,localX)
                    val start=offset.coerceIn(0,(item.text.length-1).coerceAtLeast(0))
                    val end=(start+1).coerceAtMost(item.text.length)
                    if(item.text is Spanned) {
                        item.text.getSpans(start,end,ClickableSpan::class.java).firstOrNull()?.onClick(this)
                    }
                    return true
                }
            }
            return true
        }
        return event.action==MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    fun shutdown() { generation++; imageWorker.shutdownNow() }

    private fun applyOpacity(color:Int,opacity:Float):Int = Color.argb((Color.alpha(color)*opacity).toInt().coerceIn(0,255),Color.red(color),Color.green(color),Color.blue(color))

    private fun dp(value:Float)= (value*density+0.5f).toInt()
    private fun dp(value:Int)= (value*density+0.5f).toInt()

    companion object {
        private val BLOCK_TAGS=setOf("body","div","p","section","article","main","header","footer","nav","aside",
            "h1","h2","h3","h4","h5","h6","ul","ol","li","blockquote","pre","table","tr","td","th","form")
        private val INLINE_TAGS=setOf("a","span","b","strong","i","em","u","small","sub","sup","code","label")
        private val CONTROL_TAGS=setOf("input","textarea","button","select")
    }
}
