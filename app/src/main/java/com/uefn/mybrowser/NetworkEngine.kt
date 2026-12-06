package com.uefn.mybrowser

import java.io.ByteArrayOutputStream
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

object NetworkEngine {
    private data class CacheEntry(val bytes:ByteArray,val contentType:String,val finalUrl:String,val storedAt:Long)
    private val cache=ConcurrentHashMap<String,CacheEntry>()
    private val resourceWorkers=Executors.newFixedThreadPool(8)
    @Volatile private var userAgentValue="Mozilla/5.0 (Linux; Android 12; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    init { CookieHandler.setDefault(CookieManager(null,CookiePolicy.ACCEPT_ORIGINAL_SERVER)) }

    private const val DOCUMENT_LIMIT=4*1024*1024
    private const val RESOURCE_LIMIT=8*1024*1024
    private const val TEXT_RESOURCE_LIMIT=2*1024*1024

    fun setUserAgent(value:String) {
        val normalized=value.trim()
        if(normalized.isNotEmpty() && normalized!=userAgentValue) { userAgentValue=normalized; cache.clear() }
    }

    fun getUserAgent():String=userAgentValue

    fun load(address:String):EnginePage {
        require(address.startsWith("https://",true)||address.startsWith("http://",true)) { "Only HTTP and HTTPS URLs are supported" }
        val response=fetch(address,DOCUMENT_LIMIT)
        val charsetName=response.second.substringAfter("charset=","").substringBefore(';').trim().trim('"')
        val charset=try { if(charsetName.isBlank()) Charsets.UTF_8 else Charset.forName(charsetName) } catch(_:Exception){ Charsets.UTF_8 }
        val html=response.first.toString(charset)
        // Fetch external stylesheets and scripts concurrently before DOM/CSS/JS processing.
        // This avoids the old waterfall where each resource waited for the previous one.
        val baseUrl=Regex("""(?is)<base\b[^>]*href\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.let { try { URLResolver.resolve(response.third,it) } catch(_:Exception) { response.third } }
            ?: response.third
        val resources=linkedSetOf<String>()
        Regex("""(?is)<link\b[^>]*>""").findAll(html).forEach { match ->
            val tag=match.value
            val rel=Regex("""(?i)\brel\s*=\s*["']?([^\s"' >]+)""").find(tag)?.groupValues?.get(1).orEmpty()
            val href=Regex("""(?i)\bhref\s*=\s*["']([^"']+)["']""").find(tag)?.groupValues?.get(1)
            if(rel.contains("stylesheet",true) && href!=null) try { resources += URLResolver.resolve(baseUrl,href) } catch(_:Exception) {}
        }
        Regex("""(?is)<script\b[^>]*>""").findAll(html).forEach { match ->
            val tag=match.value
            val type=Regex("""(?i)\btype\s*=\s*["']?([^\s"'>]+)""").find(tag)?.groupValues?.get(1).orEmpty()
            val src=Regex("""(?i)\bsrc\s*=\s*["']([^"']+)["']""").find(tag)?.groupValues?.get(1)
            if(src!=null && (type.isBlank() || type.contains("javascript") || type.contains("ecmascript"))) {
                try { resources += URLResolver.resolve(baseUrl,src) } catch(_:Exception) {}
            }
        }
        val prefetched=ConcurrentHashMap<String,String>()
        val tasks=resources.take(48).map { resourceUrl ->
            Callable {
                try {
                    val item=fetch(resourceUrl,TEXT_RESOURCE_LIMIT)
                    val type=item.second.substringBefore(';').trim().lowercase()
                    if(type.contains("text")||type.contains("javascript")||type.contains("css")||type.isBlank()) {
                        val encoding=Regex("""(?i)charset=([^; ]+)""").find(item.second)?.groupValues?.get(1)
                        val cs=try { if(encoding.isNullOrBlank()) Charsets.UTF_8 else Charset.forName(encoding) } catch(_:Exception) { Charsets.UTF_8 }
                        prefetched[resourceUrl]=item.first.toString(cs)
                    }
                } catch(_:Exception) {}
            }
        }
        // A single deadline bounds the whole resource-preload phase.
        resourceWorkers.invokeAll(tasks,25,TimeUnit.SECONDS)
        return HtmlEngine.parse(response.third,html) { resourceUrl ->
            prefetched[resourceUrl] ?: try {
                val item=fetch(resourceUrl,TEXT_RESOURCE_LIMIT)
                val type=item.second.substringBefore(';').trim().lowercase()
                if(type.contains("text")||type.contains("javascript")||type.contains("css")||type.isBlank()) item.first.toString(Charsets.UTF_8) else null
            } catch(_:Exception){ null }
        }
    }

    fun fetchImage(url:String):ByteArray {
        require(url.startsWith("https://",true)||url.startsWith("http://",true))
        return fetch(url,RESOURCE_LIMIT).first
    }

    private fun fetch(address:String,maxBytes:Int):Triple<ByteArray,String,String> {
        val cached=cache[address]
        if(cached!=null && System.currentTimeMillis()-cached.storedAt<60_000L)
            return Triple(cached.bytes,cached.contentType,cached.finalUrl)
        val connection=URL(address).openConnection() as URLConnection
        connection.connectTimeout=12_000; connection.readTimeout=18_000
        connection.setRequestProperty("User-Agent",userAgentValue)
        connection.setRequestProperty("Accept","text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,image/svg+xml,*/*;q=0.8")
        connection.setRequestProperty("Accept-Language","ja-JP,ja;q=0.9,en-US;q=0.8,en;q=0.7")
        connection.setRequestProperty("Accept-Encoding","gzip, deflate")
        connection.setRequestProperty("Connection","keep-alive")
        if(connection is HttpURLConnection) { connection.instanceFollowRedirects=true; connection.requestMethod="GET"; connection.connect() }
        val stream=if(connection is HttpURLConnection && connection.responseCode>=400) connection.errorStream ?: throw java.io.IOException("HTTP "+connection.responseCode) else connection.getInputStream()
        val decoded=when(connection.contentEncoding.orEmpty().lowercase()) {
            "gzip" -> GZIPInputStream(stream)
            "deflate" -> InflaterInputStream(stream)
            else -> stream
        }
        val output=ByteArrayOutputStream()
        decoded.use { input ->
            val buffer=ByteArray(16*1024); var total=0
            while(true) { val count=input.read(buffer); if(count<0) break; total+=count; require(total<=maxBytes) { "Resource exceeds size limit" }; output.write(buffer,0,count) }
        }
        val bytes=output.toByteArray(); val type=connection.contentType.orEmpty(); val finalUrl=connection.url.toString()
        if(bytes.size<=2*1024*1024) {
            if(cache.size>256) cache.entries.removeIf { System.currentTimeMillis()-it.value.storedAt>120_000L }
            cache[address]=CacheEntry(bytes,type,finalUrl,System.currentTimeMillis())
        }
        if(connection is HttpURLConnection) connection.disconnect()
        return Triple(bytes,type,finalUrl)
    }
}
