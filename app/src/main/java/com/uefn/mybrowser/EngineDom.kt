package com.uefn.mybrowser

data class EnginePage(val url: String, var title: String, val document: BrowserDocument, val styles: List<CssRule>) {
    val body: DomElement get() = document.body
}

class DomElement(val tagName: String, val attributes: MutableMap<String,String> = linkedMapOf(),
                 val children: MutableList<DomElement> = mutableListOf(), var ownText: String = "") {
    var parentElement: DomElement? = null
        private set

    fun appendChild(child: DomElement): DomElement {
        child.parentElement?.children?.remove(child)
        child.parentElement = this
        children += child
        return child
    }
    fun insertBefore(child: DomElement, reference: DomElement?): DomElement {
        if (reference == null || reference !in children) return appendChild(child)
        child.parentElement?.children?.remove(child)
        child.parentElement = this
        children.add(children.indexOf(reference), child)
        return child
    }
    fun removeChild(child: DomElement): DomElement {
        if (children.remove(child)) child.parentElement = null
        return child
    }
    fun remove() { parentElement?.removeChild(this) }
    fun hasAttribute(name: String): Boolean = attributes.containsKey(name.lowercase())
    fun getAttribute(name: String): String? = attributes[name.lowercase()]
    fun setAttribute(name: String, value: String) { attributes[name.lowercase()] = value }
    fun removeAttribute(name: String) { attributes.remove(name.lowercase()) }
    fun removeChildren() { children.forEach { it.parentElement = null }; children.clear(); ownText = "" }
    fun getTextContent(): String = if (tagName == "#text") ownText else ownText + children.joinToString("") { it.getTextContent() }
    fun setTextContent(value: String) { removeChildren(); ownText = value }
    fun getInnerHTML(): String = if (tagName == "#text") escape(ownText) else ownText + children.joinToString("") { it.serialize() }
    fun setInnerHTML(value: String) { removeChildren(); HtmlEngine.parseFragment(value).forEach(::appendChild) }
    fun serialize(): String {
        if (tagName == "#text") return escape(ownText)
        val attrs = attributes.entries.joinToString("") { " " + it.key + "=\"" + escape(it.value) + "\"" }
        if (tagName == "#document") return children.joinToString("") { it.serialize() }
        if (tagName in VOID_TAGS) return "<" + tagName + attrs + ">"
        return "<" + tagName + attrs + ">" + ownText + children.joinToString("") { it.serialize() } + "</" + tagName + ">"
    }
    fun descendants(): Sequence<DomElement> = sequence {
        for (child in children) { yield(child); yieldAll(child.descendants()) }
    }
    private fun escape(v: String) = v.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
    companion object {
        val VOID_TAGS = setOf("area","base","br","col","embed","hr","img","input","link","meta","param","source","track","wbr")
    }
}
private fun escape(v: String) = v.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")

class BrowserDocument(private val root: DomElement, var title: String) {
    val body: DomElement get() = root.descendants().firstOrNull { it.tagName == "body" } ?: root
    fun getDocumentElement(): DomElement = root
    fun getElementById(id: String): DomElement? = root.descendants().firstOrNull { it.getAttribute("id") == id }
    fun querySelector(selector: String): DomElement? = querySelectorAll(selector).firstOrNull()
    fun querySelectorAll(selector: String): List<DomElement> {
        val groups = selector.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return root.descendants().filter { element -> groups.any { CssEngine.matches(element, it) } }.toList()
    }
    fun getElementsByTagName(tag: String): List<DomElement> = root.descendants().filter { tag == "*" || it.tagName == tag.lowercase() }.toList()
    fun getElementsByClassName(name: String): List<DomElement> {
        val wanted = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        return root.descendants().filter { element ->
            val actual = element.getAttribute("class").orEmpty().split(Regex("\\s+")).toSet()
            wanted.all { it in actual }
        }.toList()
    }
    fun getElementsByName(name: String): List<DomElement> =
        root.descendants().filter { it.getAttribute("name") == name }.toList()
    fun createElement(tag: String): DomElement = DomElement(tag.lowercase())
    fun createTextNode(text: String): DomElement = DomElement("#text", ownText = text)
}

data class CssRule(val selector: String, val declarations: Map<String,String>, val specificity: Int, val order: Int)
data class CssStyle(var color: Int? = null, var backgroundColor: Int? = null, var fontSizeSp: Float? = null,
    var bold: Boolean = false, var italic: Boolean = false, var underline: Boolean = false,
    var align: String = "left", var marginTopDp: Float = 0f, var marginBottomDp: Float = 8f,
    var paddingDp: Float = 0f, var displayNone: Boolean = false)

object CssEngine {
    fun parse(css: String): List<CssRule> {
        val out = mutableListOf<CssRule>()
        Regex("(?s)([^{}]+)\\{([^{}]*)}").findAll(css).forEachIndexed { index, m ->
            val selectors = m.groupValues[1].trim()
            if (selectors.startsWith("@")) return@forEachIndexed
            val declarations = m.groupValues[2].split(';').mapNotNull {
                val p = it.indexOf(':'); if (p <= 0) null else it.substring(0,p).trim().lowercase() to it.substring(p+1).trim()
            }.toMap()
            selectors.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                out += CssRule(it, declarations, it.count { c -> c == '#' } * 100 + it.count { c -> c == '.' } * 10 + 1, index)
            }
        }
        return out
    }

    fun matches(e: DomElement, selector: String): Boolean {
        if (selector.isBlank()) return false
        val tokens = Regex("([^\\\\s>]+)|>").findAll(selector.trim()).map { it.value }.toList()
        if (tokens.isEmpty()) return false
        val compounds = mutableListOf<String>()
        val relations = mutableListOf<Char>()
        var pending = ' '
        tokens.forEach { token ->
            if (token == ">") pending = '>'
            else {
                if (compounds.isNotEmpty()) relations += pending
                compounds += token
                pending = ' '
            }
        }
        fun matchAt(node: DomElement?, index: Int): Boolean {
            if (node == null || !matchesCompound(node, compounds[index])) return false
            if (index == 0) return true
            return if (relations[index-1] == '>') matchAt(node.parentElement, index-1)
            else {
                var ancestor = node.parentElement
                while (ancestor != null) {
                    if (matchAt(ancestor, index-1)) return true
                    ancestor = ancestor.parentElement
                }
                false
            }
        }
        return matchAt(e, compounds.last())
    }

    private fun matchesCompound(e: DomElement, selector: String): Boolean {
        if (selector.contains(':')) return false
        val tag = Regex("^[A-Za-z][A-Za-z0-9_-]*|^\\\\*").find(selector)?.value ?: "*"
        if (tag != "*" && tag.lowercase() != e.tagName) return false
        val id = Regex("#([A-Za-z0-9_-]+)").find(selector)?.groupValues?.get(1)
        if (id != null && e.getAttribute("id") != id) return false
        val classes = Regex("\\\\.([A-Za-z0-9_-]+)").findAll(selector).map { it.groupValues[1] }
        val actual = e.getAttribute("class").orEmpty().split(Regex("\\\\s+")).toSet()
        if (!classes.all { it in actual }) return false
        val attrs = Regex("\\\\[([A-Za-z_:][-A-Za-z0-9_:.]*)(?:\\\\s*=\\\\s*['\\\"]?([^'\\\"\\\\]]+)['\\\"]?)?\\\\]").findAll(selector)
        for (match in attrs) {
            val name = match.groupValues[1].lowercase()
            if (!e.hasAttribute(name)) return false
            if (match.groupValues[2].isNotEmpty() && e.getAttribute(name) != match.groupValues[2]) return false
        }
        return true
    }

    fun style(e: DomElement, rules: List<CssRule>, parent: CssStyle? = null): CssStyle {
        val s = CssStyle(color=parent?.color, fontSizeSp=parent?.fontSizeSp, bold=parent?.bold ?: false,
            italic=parent?.italic ?: false, underline=parent?.underline ?: false)
        val declarations = linkedMapOf<String,String>()
        rules.filter { matches(e,it.selector) }.sortedWith(compareBy<CssRule>{it.specificity}.thenBy{it.order}).forEach { declarations.putAll(it.declarations) }
        e.getAttribute("style")?.split(';')?.forEach { val p=it.indexOf(':'); if(p>0) declarations[it.substring(0,p).trim().lowercase()]=it.substring(p+1).trim() }
        declarations.forEach { (k,raw) ->
            val v=raw.lowercase().trim()
            when(k) {
                "color" -> s.color=parseColor(v) ?: s.color
                "background","background-color" -> s.backgroundColor=parseColor(v) ?: s.backgroundColor
                "font-size" -> s.fontSizeSp=v.removeSuffix("px").removeSuffix("pt").removeSuffix("em").removeSuffix("rem").toFloatOrNull()?.let {
                    when { v.endsWith("px")->it*0.75f; v.endsWith("em")||v.endsWith("rem")->it*16f; else->it }
                } ?: s.fontSizeSp
                "font-weight" -> s.bold=v=="bold" || (v.toIntOrNull() ?: 0)>=600
                "font-style" -> s.italic=v=="italic" || v=="oblique"
                "text-decoration" -> s.underline=v.contains("underline")
                "text-align" -> s.align=v
                "margin-top" -> s.marginTopDp=v.removeSuffix("px").toFloatOrNull() ?: s.marginTopDp
                "margin-bottom" -> s.marginBottomDp=v.removeSuffix("px").toFloatOrNull() ?: s.marginBottomDp
                "margin" -> v.split(Regex("\\s+")).firstOrNull()?.removeSuffix("px")?.toFloatOrNull()?.let { s.marginTopDp=it; s.marginBottomDp=it }
                "padding" -> s.paddingDp=v.split(Regex("\\s+")).firstOrNull()?.removeSuffix("px")?.toFloatOrNull() ?: s.paddingDp
                "display" -> s.displayNone=v=="none"
            }
        }
        when(e.tagName) {
            "b","strong" -> s.bold=true
            "i","em" -> s.italic=true
            "u" -> s.underline=true
            "h1" -> s.fontSizeSp=28f
            "h2" -> s.fontSizeSp=24f
            "h3" -> s.fontSizeSp=20f
            "small" -> s.fontSizeSp=13f
        }
        return s
    }

    fun parseColor(v:String):Int? = try {
        when(v) { "black"->android.graphics.Color.BLACK; "white"->android.graphics.Color.WHITE; "red"->android.graphics.Color.RED;
            "blue"->android.graphics.Color.BLUE; "green"->android.graphics.Color.GREEN; "gray","grey"->android.graphics.Color.GRAY;
            "yellow"->android.graphics.Color.YELLOW; "transparent"->android.graphics.Color.TRANSPARENT; else->android.graphics.Color.parseColor(v) }
    } catch(_:Exception) { null }
}
