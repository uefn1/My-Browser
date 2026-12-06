package com.uefn.mybrowser

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

data class EnginePage(val url: String, val title: String, val blocks: List<PageBlock>)
data class PageBlock(val text: String, val level: Int = 0)

object NetworkEngine {
    private val cache = ConcurrentHashMap<String, ByteArray>()
    fun load(address: String): EnginePage {
        val connection = URL(address).openConnection() as URLConnection
        connection.connectTimeout = 12000
        connection.readTimeout = 20000
        connection.setRequestProperty("User-Agent", "MyBrowser/2.0 (IndependentEngine)")
        connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
        connection.setRequestProperty("Accept-Encoding", "gzip")
        connection.setRequestProperty("Connection", "keep-alive")
        val bytes = cache[address] ?: run {
            val input = if (connection is HttpURLConnection) {
                connection.instanceFollowRedirects = true
                connection.connect()
                val stream = connection.inputStream
                if (connection.contentEncoding.equals("gzip", true)) GZIPInputStream(stream) else stream
            } else connection.getInputStream()
            val output = ByteArrayOutputStream()
            input.use { it.copyTo(output) }
            output.toByteArray().also { if (it.size < 2_000_000) cache[address] = it }
        }
        val html = bytes.toString(Charsets.UTF_8)
        return HtmlEngine.parse(address, html)
    }
}

object HtmlEngine {
    fun parse(url: String, html: String): EnginePage {
        val title = Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)
            ?.let(::plainText)?.ifBlank { null } ?: url
        val body = Regex("(?is)<body[^>]*>(.*?)</body>").find(html)?.groupValues?.get(1) ?: html
        val blocks = mutableListOf<PageBlock>()
        val token = Regex("(?is)<(h[1-6]|p|div|li|blockquote|br|hr|pre)[^>]*>|</(h[1-6]|p|div|li|blockquote|pre)>")
        var cursor = 0
        var current = StringBuilder()
        var level = 0
        fun flush() {
            val value = plainText(current.toString()).trim()
            if (value.isNotEmpty()) blocks += PageBlock(value, level)
            current = StringBuilder()
        }
        token.findAll(body).forEach { match ->
            current.append(body.substring(cursor, match.range.first))
            val tag = (match.groupValues[1].ifEmpty { match.groupValues[2] }).lowercase()
            if (tag.startsWith("h") && tag.length == 2) {
                flush(); level = tag.substring(1).toIntOrNull() ?: 0
            } else if (tag == "br" || tag == "hr" || tag.startsWith("p") || tag.startsWith("div") || tag == "li" || tag == "blockquote" || tag == "pre") {
                flush(); level = if (tag == "li") 0 else level
            } else if (tag.startsWith("h") || tag == "p" || tag == "div" || tag == "li" || tag == "pre") {
                flush(); level = 0
            }
            cursor = match.range.last + 1
        }
        current.append(body.substring(cursor))
        flush()
        if (blocks.isEmpty()) blocks += PageBlock(plainText(body))
        return EnginePage(url, title, blocks)
    }

    private fun plainText(value: String): String = value
        .replace(Regex("(?is)<script[^>]*>.*?</script>"), "")
        .replace(Regex("(?is)<style[^>]*>.*?</style>"), "")
        .replace(Regex("(?is)<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        .replace(Regex("\\s+"), " ")
}
