package com.uefn.mybrowser

data class EnginePage(
    val url: String,
    var title: String,
    val document: BrowserDocument,
    val styles: List<CssRule>,
    val baseUrl: String = url
) {
    val body: DomElement get() = document.body
}

class DomElement(
    val tagName: String,
    val attributes: MutableMap<String, String> = linkedMapOf(),
    val children: MutableList<DomElement> = mutableListOf(),
    var ownText: String = ""
) {
    var parentElement: DomElement? = null
        private set

    fun appendChild(child: DomElement): DomElement {
        if (child === this || child.isAncestorOf(this)) return child
        child.parentElement?.children?.remove(child)
        child.parentElement = this
        children += child
        return child
    }

    fun insertBefore(child: DomElement, reference: DomElement?): DomElement {
        if (reference == null || reference !in children) return appendChild(child)
        if (child === this || child.isAncestorOf(this)) return child
        child.parentElement?.children?.remove(child)
        child.parentElement = this
        children.add(children.indexOf(reference), child)
        return child
    }

    private fun isAncestorOf(node: DomElement): Boolean {
        var current = node.parentElement
        while (current != null) {
            if (current === this) return true
            current = current.parentElement
        }
        return false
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
    fun removeChildren() {
        children.forEach { it.parentElement = null }
        children.clear()
        ownText = ""
    }

    fun getTextContent(): String =
        if (tagName == "#text") ownText else ownText + children.joinToString("") { it.getTextContent() }

    fun setTextContent(value: String) { removeChildren(); ownText = value }
    fun getInnerHTML(): String =
        if (tagName == "#text") escape(ownText) else ownText + children.joinToString("") { it.serialize() }

    fun setInnerHTML(value: String) {
        removeChildren()
        HtmlEngine.parseFragment(value).forEach(::appendChild)
    }

    fun serialize(): String {
        if (tagName == "#text") return escape(ownText)
        val attrs = attributes.entries.joinToString("") { " " + it.key + "=\"" + escape(it.value) + "\"" }
        if (tagName == "#document") return children.joinToString("") { it.serialize() }
        if (tagName in VOID_TAGS) return "<" + tagName + attrs + ">"
        return "<" + tagName + attrs + ">" + ownText +
            children.joinToString("") { it.serialize() } + "</" + tagName + ">"
    }

    fun descendants(): Sequence<DomElement> = sequence {
        for (child in children) {
            yield(child)
            yieldAll(child.descendants())
        }
    }

    private fun escape(v: String): String = v.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    companion object {
        val VOID_TAGS = setOf(
            "area", "base", "br", "col", "embed", "hr", "img", "input",
            "link", "meta", "param", "source", "track", "wbr"
        )
    }
}

private fun escape(v: String): String =
    v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

class BrowserDocument(private val root: DomElement, var title: String) {
    val body: DomElement get() = root.descendants().firstOrNull { it.tagName == "body" } ?: root
    fun getDocumentElement(): DomElement = root.children.firstOrNull { it.tagName == "html" } ?: root

    fun getElementById(id: String): DomElement? =
        root.descendants().firstOrNull { it.getAttribute("id") == id }

    fun querySelector(selector: String): DomElement? = querySelectorAll(selector).firstOrNull()

    fun querySelectorAll(selector: String): List<DomElement> {
        val groups = CssEngine.splitSelectorGroups(selector)
        if (groups.isEmpty()) return emptyList()
        return root.descendants().filter { element -> groups.any { CssEngine.matches(element, it) } }.toList()
    }

    fun getElementsByTagName(tag: String): List<DomElement> =
        root.descendants().filter { tag == "*" || it.tagName == tag.lowercase() }.toList()

    fun getElementsByClassName(name: String): List<DomElement> {
        val wanted = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        return root.descendants().filter { element ->
            val actual = element.getAttribute("class").orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
            wanted.all { it in actual }
        }.toList()
    }

    fun getElementsByName(name: String): List<DomElement> =
        root.descendants().filter { it.getAttribute("name") == name }.toList()

    fun createElement(tag: String): DomElement = DomElement(tag.lowercase())
    fun createTextNode(text: String): DomElement = DomElement("#text", ownText = text)
}

data class CssRule(
    val selector: String,
    val declarations: Map<String, String>,
    val specificity: Int,
    val order: Int,
    val important: Set<String> = emptySet()
)

data class CssStyle(
    var color: Int? = null,
    var backgroundColor: Int? = null,
    var fontSizeSp: Float? = null,
    var fontFamily: String? = null,
    var bold: Boolean = false,
    var italic: Boolean = false,
    var underline: Boolean = false,
    var align: String = "left",
    var marginTopDp: Float = 0f,
    var marginBottomDp: Float = 8f,
    var marginLeftDp: Float = 0f,
    var marginRightDp: Float = 0f,
    var paddingDp: Float = 0f,
    var paddingLeftDp: Float = 0f,
    var paddingRightDp: Float = 0f,
    var displayNone: Boolean = false,
    var visibilityHidden: Boolean = false,
    var display: String? = null,
    var lineHeight: Float? = null,
    var opacity: Float = 1f,
    var flexDirection: String = "column",
    var alignItems: String? = null,
    var justifyContent: String? = null,
    var gapDp: Float = 0f,
    var widthDp: Float? = null,
    var widthPercent: Float? = null,
    var heightDp: Float? = null,
    var maxWidthDp: Float? = null,
    var borderColor: Int? = null,
    var borderWidthDp: Float = 0f,
    var borderRadiusDp: Float = 0f,
    var customProperties: Map<String, String> = emptyMap()
)

object CssEngine {
    private data class DeclarationSet(val values: Map<String, String>, val important: Set<String>)
    private data class Winner(
        val value: String,
        val important: Boolean,
        val specificity: Int,
        val order: Int
    )

    fun parse(css: String): List<CssRule> {
        val out = mutableListOf<CssRule>()
        parseSheet(css, out)
        return out
    }

    private fun parseSheet(css: String, out: MutableList<CssRule>) {
        var index = 0
        while (index < css.length) {
            index = skipSpaceAndComments(css, index)
            if (index >= css.length) break

            val open = findTopLevel(css, '{', index)
            val semicolon = findTopLevel(css, ';', index)
            if (semicolon >= 0 && (open < 0 || semicolon < open)) {
                index = semicolon + 1
                continue
            }
            if (open < 0) break
            val close = findMatchingBrace(css, open)
            if (close < 0) break

            val header = css.substring(index, open).trim()
            val body = css.substring(open + 1, close)
            index = close + 1
            if (header.isEmpty()) continue

            val lowerHeader = header.lowercase()
            when {
                lowerHeader.startsWith("@media") -> {
                    // Screen media is the browser target. Print-only rules are excluded.
                    if (!lowerHeader.contains("print")) parseSheet(body, out)
                }
                lowerHeader.startsWith("@supports") ||
                    lowerHeader.startsWith("@layer") ||
                    lowerHeader.startsWith("@container") -> parseSheet(body, out)
                lowerHeader.startsWith("@") -> Unit // keyframes, font-face and unknown at-rules
                else -> {
                    val parsed = parseDeclarations(body)
                    if (parsed.values.isNotEmpty()) {
                        splitSelectorGroups(header).forEach { selector ->
                            out += CssRule(selector, parsed.values, specificity(selector), out.size, parsed.important)
                        }
                    }
                }
            }
        }
    }

    private fun skipSpaceAndComments(source: String, start: Int): Int {
        var i = start
        while (i < source.length) {
            if (source[i].isWhitespace()) {
                i++
            } else if (source.startsWith("/*", i)) {
                val end = source.indexOf("*/", i + 2)
                i = if (end < 0) source.length else end + 2
            } else break
        }
        return i
    }

    private fun findTopLevel(source: String, target: Char, start: Int): Int {
        var quote = '\u0000'
        var parens = 0
        var brackets = 0
        var i = start
        while (i < source.length) {
            val c = source[i]
            if (quote != '\u0000') {
                if (c == '\\' && i + 1 < source.length) i++
                else if (c == quote) quote = '\u0000'
            } else when {
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2)
                    if (end < 0) return -1
                    i = end + 1
                }
                c == '"' || c == '\'' -> quote = c
                c == '(' -> parens++
                c == ')' -> parens = (parens - 1).coerceAtLeast(0)
                c == '[' -> brackets++
                c == ']' -> brackets = (brackets - 1).coerceAtLeast(0)
                c == target && parens == 0 && brackets == 0 -> return i
            }
            i++
        }
        return -1
    }

    private fun findMatchingBrace(source: String, open: Int): Int {
        var depth = 1
        var quote = '\u0000'
        var i = open + 1
        while (i < source.length) {
            val c = source[i]
            if (quote != '\u0000') {
                if (c == '\\' && i + 1 < source.length) i++
                else if (c == quote) quote = '\u0000'
            } else when {
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2)
                    if (end < 0) return -1
                    i = end + 1
                }
                c == '"' || c == '\'' -> quote = c
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun parseDeclarations(source: String): DeclarationSet {
        val values = linkedMapOf<String, String>()
        val important = mutableSetOf<String>()
        splitTopLevel(source, ';').forEach { declaration ->
            val colon = findTopLevel(declaration, ':', 0)
            if (colon <= 0) return@forEach
            val rawName = declaration.substring(0, colon).trim()
            val name = if (rawName.startsWith("--")) rawName else rawName.lowercase()
            var value = declaration.substring(colon + 1).trim()
            if (name.isEmpty() || value.isEmpty()) return@forEach
            val isImportant = Regex("(?i)\\s*!\\s*important\\s*$").containsMatchIn(value)
            if (isImportant) {
                value = value.replace(Regex("(?i)\\s*!\\s*important\\s*$"), "").trim()
                important += name
            }
            values[name] = value
        }
        return DeclarationSet(values, important)
    }

    private fun splitTopLevel(source: String, separator: Char): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var quote = '\u0000'
        var parens = 0
        var brackets = 0
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (quote != '\u0000') {
                if (c == '\\' && i + 1 < source.length) i++
                else if (c == quote) quote = '\u0000'
            } else when {
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2)
                    if (end < 0) break
                    i = end + 1
                }
                c == '"' || c == '\'' -> quote = c
                c == '(' -> parens++
                c == ')' -> parens = (parens - 1).coerceAtLeast(0)
                c == '[' -> brackets++
                c == ']' -> brackets = (brackets - 1).coerceAtLeast(0)
                c == separator && parens == 0 && brackets == 0 -> {
                    parts += source.substring(start, i)
                    start = i + 1
                }
            }
            i++
        }
        parts += source.substring(start)
        return parts
    }

    fun splitSelectorGroups(source: String): List<String> =
        splitTopLevel(source, ',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun specificity(selector: String): Int {
        val withoutAttributes = selector.replace(Regex("\\[[^]]*]"), " ")
        val ids = Regex("#[A-Za-z0-9_-]+").findAll(withoutAttributes).count()
        val classes = Regex("\\.[A-Za-z0-9_-]+").findAll(withoutAttributes).count()
        val attributes = Regex("\\[[^]]*]").findAll(selector).count()
        val pseudoElements = Regex("::[A-Za-z-]+").findAll(selector).count()
        val pseudos = Regex("(?<!:):[A-Za-z-]+").findAll(withoutAttributes).count()
        val tags = Regex("(^|[\\s>+~])([A-Za-z][A-Za-z0-9_-]*)").findAll(withoutAttributes).count()
        return ids * 10_000 + (classes + attributes + pseudos) * 100 + (tags + pseudoElements)
    }

    private data class CompoundParts(
        val tag: String,
        val ids: List<String>,
        val classes: List<String>,
        val attributes: List<String>,
        val pseudos: List<Pair<String, String?>>
    )

    private fun parseCompound(selector: String): CompoundParts? {
        var i = 0
        val tag = StringBuilder()
        val ids = mutableListOf<String>()
        val classes = mutableListOf<String>()
        val attributes = mutableListOf<String>()
        val pseudos = mutableListOf<Pair<String, String?>>()
        while (i < selector.length && selector[i] !in charArrayOf('#', '.', '[', ':')) tag.append(selector[i++])
        val tagName = tag.toString().trim().ifEmpty { "*" }
        while (i < selector.length) {
            when (selector[i]) {
                '#', '.' -> {
                    val marker = selector[i++]
                    val start = i
                    while (i < selector.length && (selector[i].isLetterOrDigit() || selector[i] == '-' || selector[i] == '_' || selector[i] == '|')) i++
                    if (start == i) return null
                    val value = selector.substring(start, i)
                    if (marker == '#') ids += value else classes += value
                }
                '[' -> {
                    val end = findClosing(selector, i, '[', ']')
                    if (end < 0) return null
                    attributes += selector.substring(i + 1, end).trim()
                    i = end + 1
                }
                ':' -> {
                    i++
                    if (i < selector.length && selector[i] == ':') i++
                    val start = i
                    while (i < selector.length && (selector[i].isLetterOrDigit() || selector[i] == '-')) i++
                    if (start == i) return null
                    val name = selector.substring(start, i).lowercase()
                    var argument: String? = null
                    if (i < selector.length && selector[i] == '(') {
                        val end = findClosing(selector, i, '(', ')')
                        if (end < 0) return null
                        argument = selector.substring(i + 1, end).trim()
                        i = end + 1
                    }
                    pseudos += name to argument
                }
                else -> return null
            }
        }
        return CompoundParts(tagName, ids, classes, attributes, pseudos)
    }

    private fun findClosing(source: String, start: Int, opening: Char, closing: Char): Int {
        var depth = 0
        var quote = '\u0000'
        for (i in start until source.length) {
            val c = source[i]
            if (quote != '\u0000') {
                if (c == '\\' && i + 1 < source.length) continue
                if (c == quote) quote = '\u0000'
            } else when (c) {
                '"', '\'' -> quote = c
                opening -> depth++
                closing -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    fun matches(e: DomElement, selector: String): Boolean {
        val tokens = tokenizeSelector(selector) ?: return false
        if (tokens.first.isEmpty()) return false
        fun matchAt(node: DomElement?, index: Int): Boolean {
            if (node == null || !matchesCompound(node, tokens.first[index])) return false
            if (index == 0) return true
            return when (tokens.second[index - 1]) {
                '>' -> matchAt(node.parentElement, index - 1)
                '+' -> {
                    val siblings = node.parentElement?.children ?: return false
                    val position = siblings.indexOf(node)
                    position > 0 && matchAt(siblings[position - 1], index - 1)
                }
                '~' -> {
                    val siblings = node.parentElement?.children ?: return false
                    val position = siblings.indexOf(node)
                    position > 0 && (position - 1 downTo 0).any { matchAt(siblings[it], index - 1) }
                }
                else -> {
                    var ancestor = node.parentElement
                    while (ancestor != null) {
                        if (matchAt(ancestor, index - 1)) return true
                        ancestor = ancestor.parentElement
                    }
                    false
                }
            }
        }
        return matchAt(e, tokens.first.lastIndex)
    }

    private fun tokenizeSelector(selector: String): Pair<List<String>, List<Char>>? {
        val compounds = mutableListOf<String>()
        val relations = mutableListOf<Char>()
        val current = StringBuilder()
        var quote = '\u0000'
        var brackets = 0
        var parens = 0
        var pending = ' '
        var explicit = false
        fun flush() {
            val value = current.toString().trim()
            if (value.isNotEmpty()) {
                if (compounds.isNotEmpty()) relations += pending
                compounds += value
                current.setLength(0)
                pending = ' '
                explicit = false
            }
        }
        for (c in selector.trim()) {
            if (quote != '\u0000') {
                current.append(c)
                if (c == quote) quote = '\u0000'
            } else when {
                c == '"' || c == '\'' -> { quote = c; current.append(c) }
                c == '[' -> { brackets++; current.append(c) }
                c == ']' -> { brackets--; current.append(c) }
                c == '(' -> { parens++; current.append(c) }
                c == ')' -> { parens--; current.append(c) }
                brackets == 0 && parens == 0 && c.isWhitespace() -> {
                    flush()
                    if (!explicit && compounds.isNotEmpty()) pending = ' '
                }
                brackets == 0 && parens == 0 && c in charArrayOf('>', '+', '~') -> {
                    flush()
                    pending = c
                    explicit = true
                }
                else -> current.append(c)
            }
        }
        flush()
        if (compounds.size != relations.size + 1) return null
        return compounds to relations
    }

    private fun matchesCompound(e: DomElement, selector: String): Boolean {
        val parts = parseCompound(selector) ?: return false
        if (parts.tag != "*" && parts.tag.lowercase() != e.tagName) return false
        if (parts.ids.any { e.getAttribute("id") != it }) return false
        val actualClasses = e.getAttribute("class").orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        if (parts.classes.any { it !in actualClasses }) return false
        if (parts.attributes.any { !matchesAttribute(e, it) }) return false
        if (parts.pseudos.any { !matchesPseudo(e, it.first, it.second) }) return false
        return true
    }

    private fun matchesAttribute(e: DomElement, expression: String): Boolean {
        val operators = listOf("~=", "|=", "^=", "$=", "*=", "=")
        var operator: String? = null
        var position = -1
        var quote = '\u0000'
        for (i in expression.indices) {
            val c = expression[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '"' || c == '\'') quote = c
            else {
                val found = operators.firstOrNull { expression.startsWith(it, i) }
                if (found != null) { operator = found; position = i; break }
            }
        }
        val name = (if (position < 0) expression else expression.substring(0, position)).trim().lowercase()
        if (name.isEmpty() || !e.hasAttribute(name)) return false
        if (operator == null) return true
        var expected = expression.substring(position + operator.length).trim()
        var insensitive = false
        if (expected.endsWith(" i", true)) {
            insensitive = true
            expected = expected.dropLast(2).trim()
        } else if (expected.endsWith(" s", true)) expected = expected.dropLast(2).trim()
        if (expected.length >= 2 && (expected.first() == '"' || expected.first() == '\'') && expected.last() == expected.first()) {
            expected = expected.substring(1, expected.length - 1)
        }
        val actual = e.getAttribute(name).orEmpty()
        val a = if (insensitive) actual.lowercase() else actual
        val b = if (insensitive) expected.lowercase() else expected
        return when (operator) {
            "=" -> a == b
            "~=" -> b.isNotEmpty() && a.split(Regex("\\s+")).contains(b)
            "|=" -> a == b || a.startsWith("$b-")
            "^=" -> b.isNotEmpty() && a.startsWith(b)
            "$=" -> b.isNotEmpty() && a.endsWith(b)
            "*=" -> b.isNotEmpty() && a.contains(b)
            else -> false
        }
    }

    private fun matchesPseudo(e: DomElement, name: String, argument: String?): Boolean {
        val parent = e.parentElement
        val siblings = parent?.children.orEmpty().filter { it.tagName != "#text" }
        val index = siblings.indexOf(e) + 1
        return when (name) {
            "root" -> e.tagName == "html" || parent?.tagName == "#document"
            "first-child" -> index == 1
            "last-child" -> index > 0 && index == siblings.size
            "only-child" -> index == 1 && siblings.size == 1
            "first-of-type" -> siblings.filter { it.tagName == e.tagName }.firstOrNull() === e
            "last-of-type" -> siblings.filter { it.tagName == e.tagName }.lastOrNull() === e
            "only-of-type" -> siblings.count { it.tagName == e.tagName } == 1
            "nth-child" -> nthMatches(index, argument)
            "nth-last-child" -> nthMatches(siblings.size - index + 1, argument)
            "nth-of-type" -> nthMatches(siblings.filter { it.tagName == e.tagName }.indexOf(e) + 1, argument)
            "not" -> argument?.let { !splitSelectorGroups(it).any { selector -> matches(e, selector) } } ?: false
            "is", "where", "matches" -> argument?.let { splitSelectorGroups(it).any { selector -> matches(e, selector) } } ?: false
            "empty" -> e.children.none { it.tagName != "#text" || it.ownText.isNotEmpty() }
            "checked" -> e.hasAttribute("checked") || e.getAttribute("aria-checked") == "true"
            "disabled" -> e.hasAttribute("disabled")
            "enabled" -> e.tagName in setOf("input", "button", "select", "textarea") && !e.hasAttribute("disabled")
            "required" -> e.hasAttribute("required")
            "optional" -> e.tagName in setOf("input", "select", "textarea") && !e.hasAttribute("required")
            "link", "any-link" -> e.tagName == "a" && e.hasAttribute("href")
            "scope" -> true
            "hover", "active", "focus", "focus-visible", "focus-within", "visited" -> false
            "before", "after", "first-line", "first-letter" -> false
            "contains" -> argument?.trim('\'', '"')?.let { e.getTextContent().contains(it, true) } ?: false
            else -> false
        }
    }

    private fun nthMatches(index: Int, expression: String?): Boolean {
        if (index <= 0 || expression.isNullOrBlank()) return false
        val value = expression.replace(" ", "").lowercase()
        if (value == "odd") return index % 2 == 1
        if (value == "even") return index % 2 == 0
        val nAt = value.indexOf('n')
        if (nAt < 0) return value.toIntOrNull() == index
        val aText = value.substring(0, nAt)
        val bText = value.substring(nAt + 1)
        val a = when (aText) { "", "+" -> 1; "-" -> -1; else -> aText.toIntOrNull() ?: return false }
        val b = if (bText.isEmpty()) 0 else bText.toIntOrNull() ?: return false
        if (a == 0) return index == b
        val delta = index - b
        return delta % a == 0 && delta / a >= 0
    }

    fun style(e: DomElement, rules: List<CssRule>, parent: CssStyle? = null): CssStyle {
        val s = CssStyle(
            color = parent?.color,
            fontSizeSp = parent?.fontSizeSp,
            fontFamily = parent?.fontFamily,
            bold = parent?.bold ?: false,
            italic = parent?.italic ?: false,
            underline = parent?.underline ?: false,
            align = parent?.align ?: "left",
            lineHeight = parent?.lineHeight,
            alignItems = parent?.alignItems,
            justifyContent = parent?.justifyContent,
            gapDp = parent?.gapDp ?: 0f
        )
        val winners = linkedMapOf<String, Winner>()
        fun add(values: Map<String, String>, important: Set<String>, specificity: Int, order: Int) {
            values.forEach { (key, value) ->
                val candidate = Winner(value, key in important, specificity, order)
                val previous = winners[key]
                if (previous == null ||
                    compareValuesBy(candidate, previous, Winner::important, Winner::specificity, Winner::order) >= 0
                ) winners[key] = candidate
            }
        }
        rules.filter { matches(e, it.selector) }.forEach {
            add(it.declarations, it.important, it.specificity, it.order)
        }
        e.getAttribute("style")?.let { inline ->
            val parsed = parseDeclarations(inline)
            add(parsed.values, parsed.important, 1_000_000, Int.MAX_VALUE)
        }
        val customProperties = parent?.customProperties?.toMutableMap() ?: linkedMapOf()
        winners.forEach { (key, winner) ->
            if (key.startsWith("--")) customProperties[key] = winner.value
        }
        s.customProperties = customProperties

        val declarations = winners.filterKeys { !it.startsWith("--") }.mapNotNull { (key, winner) ->
            resolveCssVariables(winner.value, customProperties)?.let { key to it }
        }.toMap()
        declarations.forEach { (key, raw) ->
            val v = raw.trim()
            val lower = v.lowercase()
            when (key) {
                "color" -> s.color = parseColor(v) ?: s.color
                "background", "background-color" -> s.backgroundColor = parseColor(v) ?: s.backgroundColor
                "font-size" -> parseLength(v, s.fontSizeSp ?: 16f)?.let { s.fontSizeSp = it }
                "font-family" -> s.fontFamily = v.substringBefore(',').trim().trim('"', '\'')
                "font-weight" -> s.bold = lower == "bold" || (lower.toIntOrNull() ?: 0) >= 600
                "font-style" -> s.italic = lower == "italic" || lower == "oblique"
                "text-decoration", "text-decoration-line" -> s.underline = lower.contains("underline")
                "text-align" -> s.align = lower
                "margin-top" -> parseLength(v, 0f)?.let { s.marginTopDp = it }
                "margin-bottom" -> parseLength(v, 0f)?.let { s.marginBottomDp = it }
                "margin-left" -> parseLength(v, 0f)?.let { s.marginLeftDp = it }
                "margin-right" -> parseLength(v, 0f)?.let { s.marginRightDp = it }
                "margin" -> parseBoxLengths(v)?.let {
                    s.marginTopDp = it[0]; s.marginRightDp = it[1]
                    s.marginBottomDp = it[2]; s.marginLeftDp = it[3]
                }
                "padding-top" -> parseLength(v, 0f)?.let { s.paddingDp = it }
                "padding-left" -> parseLength(v, 0f)?.let { s.paddingLeftDp = it }
                "padding-right" -> parseLength(v, 0f)?.let { s.paddingRightDp = it }
                "padding" -> parseBoxLengths(v)?.let {
                    s.paddingDp = it[0]; s.paddingRightDp = it[1]; s.paddingLeftDp = it[3]
                }
                "display" -> { s.display = lower; s.displayNone = lower == "none" }
                "visibility" -> s.visibilityHidden = lower == "hidden" || lower == "collapse"
                "line-height" -> {
                    s.lineHeight = when {
                        lower == "normal" -> null
                        lower.endsWith("px") -> parseLength(v, 0f)?.div(16f)
                        else -> lower.toFloatOrNull()
                    }
                }
                "opacity" -> s.opacity = lower.toFloatOrNull()?.coerceIn(0f, 1f) ?: s.opacity
                "flex-direction" -> s.flexDirection = lower
                "align-items" -> s.alignItems = lower
                "justify-content" -> s.justifyContent = lower
                "gap", "row-gap", "column-gap" -> parseLength(v, 0f)?.let { s.gapDp = it }
                "width" -> {
                    if (lower.endsWith("%")) s.widthPercent = lower.removeSuffix("%").toFloatOrNull()
                    else parseLength(v, 0f)?.let { s.widthDp = it }
                }
                "max-width" -> parseLength(v, 0f)?.let { s.maxWidthDp = it }
                "height", "min-height" -> parseLength(v, 0f)?.let { s.heightDp = it }
                "border-width" -> parseLength(v, 0f)?.let { s.borderWidthDp = it }
                "border-radius" -> parseLength(v.substringBefore(' '), 0f)?.let { s.borderRadiusDp = it }
                "border-color" -> s.borderColor = parseColor(v) ?: s.borderColor
                "border" -> {
                    v.split(Regex("\\s+")).forEach { part ->
                        parseLength(part, 0f)?.let { s.borderWidthDp = it }
                        parseColor(part)?.let { s.borderColor = it }
                    }
                }
            }
        }
        when (e.tagName) {
            "b", "strong" -> s.bold = true
            "i", "em" -> s.italic = true
            "u" -> s.underline = true
            "h1" -> if (s.fontSizeSp == null) s.fontSizeSp = 28f
            "h2" -> if (s.fontSizeSp == null) s.fontSizeSp = 24f
            "h3" -> if (s.fontSizeSp == null) s.fontSizeSp = 20f
            "small" -> if (s.fontSizeSp == null) s.fontSizeSp = 13f
        }
        return s
    }

    private fun resolveCssVariables(
        source: String,
        variables: Map<String, String>,
        resolving: Set<String> = emptySet(),
        depth: Int = 0
    ): String? {
        if (depth > 16) return null
        val output = StringBuilder()
        var index = 0
        while (index < source.length) {
            if (source.regionMatches(index, "var(", 0, 4, ignoreCase = true)) {
                val open = index + 3
                val close = findCssClosingParen(source, open)
                if (close < 0) return null
                val arguments = splitTopLevel(source.substring(open + 1, close), ',')
                val name = arguments.firstOrNull()?.trim().orEmpty()
                if (!name.startsWith("--")) return null
                val replacement = if (name in resolving) null else variables[name]?.let {
                    resolveCssVariables(it, variables, resolving + name, depth + 1)
                }
                val fallback = if (replacement == null && arguments.size > 1) {
                    resolveCssVariables(arguments.drop(1).joinToString(","), variables, resolving, depth + 1)
                } else null
                val resolved = replacement ?: fallback ?: return null
                output.append(resolved)
                index = close + 1
            } else {
                output.append(source[index])
                index++
            }
        }
        return output.toString()
    }

    private fun findCssClosingParen(source: String, open: Int): Int {
        var depth = 0
        var quote = '\u0000'
        var escaped = false
        for (index in open until source.length) {
            val c = source[index]
            if (quote != '\u0000') {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) quote = '\u0000'
            } else when (c) {
                '"', '\'' -> quote = c
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return -1
    }

    private fun parseLength(raw: String, inherited: Float): Float? {
        val v = raw.trim().lowercase()
        if (v == "inherit") return inherited
        val n = v.removeSuffix("px").removeSuffix("pt").removeSuffix("em").removeSuffix("rem")
            .removeSuffix("%").toFloatOrNull() ?: return null
        return when {
            v.endsWith("px") -> n * 0.75f
            v.endsWith("pt") -> n
            v.endsWith("em") || v.endsWith("rem") -> n * inherited
            v.endsWith("%") -> inherited * n / 100f
            else -> n
        }
    }

    private fun parseBoxLengths(value: String): List<Float>? {
        val parts = value.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val nums = parts.map { parseLength(it, 0f) ?: return null }
        return when (nums.size) {
            1 -> listOf(nums[0], nums[0], nums[0], nums[0])
            2 -> listOf(nums[0], nums[1], nums[0], nums[1])
            3 -> listOf(nums[0], nums[1], nums[2], nums[1])
            else -> listOf(nums[0], nums[1], nums[2], nums[3])
        }
    }

    fun parseColor(raw: String): Int? {
        val value = raw.trim().lowercase()
        if (value.startsWith("rgb(") || value.startsWith("rgba(")) {
            val parts = value.substringAfter('(').substringBeforeLast(')').split(',').map { it.trim() }
            if (parts.size >= 3) {
                fun channel(s: String): Int = if (s.endsWith("%")) {
                    ((s.dropLast(1).toFloatOrNull() ?: 0f) * 2.55f).toInt().coerceIn(0, 255)
                } else (s.toFloatOrNull() ?: 0f).toInt().coerceIn(0, 255)
                val alpha = if (parts.size > 3) {
                    val a = parts[3].toFloatOrNull() ?: 1f
                    if (a <= 1f) (a * 255).toInt() else a.toInt()
                } else 255
                return android.graphics.Color.argb(
                    alpha.coerceIn(0, 255), channel(parts[0]), channel(parts[1]), channel(parts[2])
                )
            }
        }
        return try {
            when (value) {
                "black" -> android.graphics.Color.BLACK
                "white" -> android.graphics.Color.WHITE
                "red" -> android.graphics.Color.RED
                "blue" -> android.graphics.Color.BLUE
                "green" -> android.graphics.Color.GREEN
                "gray", "grey" -> android.graphics.Color.GRAY
                "yellow" -> android.graphics.Color.YELLOW
                "transparent" -> android.graphics.Color.TRANSPARENT
                "rebeccapurple" -> android.graphics.Color.rgb(102, 51, 153)
                else -> android.graphics.Color.parseColor(value)
            }
        } catch (_: Exception) {
            null
        }
    }
}
