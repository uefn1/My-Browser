package com.uefn.mybrowser

object HtmlEngine {
    fun parse(url: String, html: String, externalText: (String) -> String? = { null }): EnginePage {
        val root = parseTree(html)
        val title = root.descendants().firstOrNull { it.tagName=="title" }?.getTextContent()?.trim().orEmpty().ifBlank { url }
        val baseUrl = root.descendants().firstOrNull { it.tagName=="base" }?.getAttribute("href")?.let { href ->
            try { URLResolver.resolve(url, href) } catch (_: Exception) { url }
        } ?: url
        val css = StringBuilder()
        fun appendStylesheet(source:String, sourceUrl:String, depth:Int=0) {
            if(depth>3 || source.isBlank()) return
            val imports=Regex("""(?i)@import\s+(?:url\(\s*['"]?([^'")]+)['"]?\s*\)|['"]([^'"]+)['"])[^;]*;""")
            var cursor=0
            imports.findAll(source).forEach { match ->
                css.append(source.substring(cursor,match.range.first)).append('\n')
                val imported=match.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty()
                try {
                    val target=URLResolver.resolve(sourceUrl,imported)
                    externalText(target)?.let { appendStylesheet(it,target,depth+1) }
                } catch(_:Exception) {}
                cursor=match.range.last+1
            }
            css.append(source.substring(cursor)).append('\n')
        }
        root.descendants().filter { it.tagName=="style" && !it.getAttribute("media").orEmpty().contains("print",true) }
            .forEach { appendStylesheet(it.getTextContent(),baseUrl) }
        root.descendants().filter {
            it.tagName=="link" && it.getAttribute("rel").orEmpty().contains("stylesheet",true) &&
                !it.getAttribute("media").orEmpty().contains("print",true)
        }.take(32).forEach {
            val href=it.getAttribute("href") ?: return@forEach
            try {
                val target=URLResolver.resolve(baseUrl,href)
                externalText(target)?.let { text -> appendStylesheet(text,target) }
            } catch(_:Exception) {}
        }
        val document=BrowserDocument(root,title)
        root.descendants().filter { it.tagName=="script" }.take(80).toList().forEach { script ->
            val type=script.getAttribute("type").orEmpty().substringBefore(';').trim().lowercase()
            val executableTypes=setOf("", "text/javascript", "application/javascript", "application/x-javascript",
                "text/ecmascript", "application/ecmascript")
            if(type !in executableTypes) return@forEach
            val source=script.getAttribute("src")
            val code=if(!source.isNullOrBlank()) {
                try { externalText(URLResolver.resolve(baseUrl,source)) } catch(_:Exception){ null }
            } else script.getTextContent()
            if (!code.isNullOrBlank() && code.length<=2_000_000) {
                try { BrowserScriptEngine.execute(code,document) } catch(_:Exception) {}
            }
        }
        // Run listeners after all synchronous page scripts have completed.
        try { BrowserScriptEngine.dispatchEvent(document,document.getDocumentElement(),"DOMContentLoaded") } catch(_:Exception) {}
        try { BrowserScriptEngine.dispatchEvent(document,document.body,"load") } catch(_:Exception) {}
        return EnginePage(url, document.title.ifBlank { title }, document, CssEngine.parse(css.toString()), baseUrl)
    }

    fun parseFragment(html:String):List<DomElement> = parseTree(html).children

    private fun parseTree(src:String):DomElement {
        val root=DomElement("#document"); val stack=ArrayDeque<DomElement>(); stack.addLast(root); var i=0
        fun closeOpen(vararg tags:String) {
            val index=stack.indexOfLast { it.tagName in tags }
            if(index>0) while(stack.size>index) stack.removeLast()
        }
        while(i<src.length) {
            if(src.startsWith("<!--",i)) { val e=src.indexOf("-->",i+4); i=if(e<0) src.length else e+3; continue }
            if(src[i]!='<') {
                val n=src.indexOf('<',i).let { if(it<0) src.length else it }
                stack.last().appendChild(DomElement("#text",ownText=decode(src.substring(i,n)))); i=n; continue
            }
            val end=findTagEnd(src,i+1)
            if(end<0) { stack.last().appendChild(DomElement("#text",ownText="<")); i++; continue }
            val token=src.substring(i+1,end).trim(); i=end+1
            if(token.isEmpty() || token.startsWith("!") || token.startsWith("?")) continue
            val closing=token.startsWith("/")
            val body=if(closing) token.substring(1).trim() else token
            val tag=Regex("^([A-Za-z0-9:-]+)").find(body)?.groupValues?.get(1)?.lowercase() ?: continue
            if(closing) { val index=stack.indexOfLast { it.tagName==tag }; if(index>0) while(stack.size>index) stack.removeLast(); continue }
            when(tag) {
                "li" -> closeOpen("li")
                "dt","dd" -> closeOpen("dt","dd")
                "tr" -> { closeOpen("td","th"); closeOpen("tr") }
                "td","th" -> closeOpen("td","th")
                "option" -> closeOpen("option")
                "p","div","section","article","header","footer","main","nav","ul","ol","table","form","h1","h2","h3","h4","h5","h6" -> closeOpen("p")
            }
            val node=DomElement(tag,parseAttributes(body.substring(tag.length))); stack.last().appendChild(node)
            if(tag in DomElement.VOID_TAGS) continue
            if(tag=="script" || tag=="style") {
                val close=Regex("(?is)</"+tag+"\\s*>").find(src,i)
                if(close!=null) { node.appendChild(DomElement("#text",ownText=src.substring(i,close.range.first))); i=close.range.last+1 }
                continue
            }
            if(tag=="p" && stack.last().tagName=="p") stack.removeLast()
            stack.addLast(node)
        }
        return root
    }

    private fun findTagEnd(s:String,start:Int):Int {
        var q='\u0000'
        for(i in start until s.length) { val c=s[i]; if(q!='\u0000') { if(c==q) q='\u0000' } else if(c=='"' || c=='\'') q=c else if(c=='>') return i }
        return -1
    }

    private fun parseAttributes(s:String):MutableMap<String,String> {
        val out=linkedMapOf<String,String>()
        val regex=Regex("""([A-Za-z_:][-A-Za-z0-9_:.]*)\s*(?:=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>]+)))?""")
        regex.findAll(s).forEach { m ->
            val key=m.groupValues[1].lowercase()
            val value=m.groupValues.drop(2).firstOrNull { it.isNotEmpty() } ?: ""
            out[key]=decode(value)
        }
        return out
    }

    private fun decode(s:String):String {
        val named=mapOf("amp" to "&","lt" to "<","gt" to ">","quot" to "\"","apos" to "'","nbsp" to " ","copy" to "©","reg" to "®","mdash" to "—","ndash" to "–","hellip" to "…")
        return Regex("&(#x[0-9a-fA-F]+|#\\d+|[A-Za-z]+);?").replace(s) { m ->
            val k=m.groupValues[1]
            when {
                k.startsWith("#x",true)->k.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
                k.startsWith("#")->k.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
                else->named[k] ?: m.value
            }
        }
    }
}

object URLResolver {
    fun resolve(base:String,relative:String):String = java.net.URL(java.net.URL(base),relative).toString()
}
