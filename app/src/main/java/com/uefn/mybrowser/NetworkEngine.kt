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
import java.util.zip.GZIPInputStream

object NetworkEngine {
    private data class CacheEntry(val bytes:ByteArray,val contentType:String,val finalUrl:String,val storedAt:Long)
    private val cache=ConcurrentHashMap<String,CacheEntry>()
    init { CookieHandler.setDefault(CookieManager(null,CookiePolicy.ACCEPT_ORIGINAL_SERVER)) }

    private const val DOCUMENT_LIMIT=4*1024*1024
    private const val RESOURCE_LIMIT=8*1024*1024

    fun load(address:String):EnginePage {
        require(address.startsWith("https://",true)||address.startsWith("http://",true)) { "Only HTTP and HTTPS URLs are supported" }
        val response=fetch(address,DOCUMENT_LIMIT)
        val charsetName=response.second.substringAfter("charset=","").substringBefore(';').trim().trim('"')
        val charset=try { if(charsetName.isBlank()) Charsets.UTF_8 else Charset.forName(charsetName) } catch(_:Exception){ Charsets.UTF_8 }
        val html=response.first.toString(charset)
        return HtmlEngine.parse(response.third,html) { resourceUrl ->
            try {
                val item=fetch(resourceUrl,DOCUMENT_LIMIT)
                val type=item.second.substringBefore(';').trim().lowercase()
                if(type.contains("text")||type.contains("javascript")||type.contains("css")||type.isBlank()) item.first.toString(Charsets.UTF_8) else null
            } catch(_:Exception){ null }
        }
    }

    fun fetchImage(url:String):ByteArray {
        require(url.startsWith("https://",true)||url.startsWith("http://",true))
        return fetch(url,RESOURCE_LIMIT).first
    }

    fun fetchText(url:String):String {
        require(url.startsWith("https://",true)||url.startsWith("http://",true))
        val response=fetch(url,DOCUMENT_LIMIT)
        val charsetName=response.second.substringAfter("charset=","").substringBefore(';').trim().trim('"')
        val charset=try { if(charsetName.isBlank()) Charsets.UTF_8 else Charset.forName(charsetName) }
            catch(_:Exception) { Charsets.UTF_8 }
        return response.first.toString(charset)
    }

    private fun fetch(address:String,maxBytes:Int):Triple<ByteArray,String,String> {
        val cached=cache[address]
        if(cached!=null && System.currentTimeMillis()-cached.storedAt<60_000L)
            return Triple(cached.bytes,cached.contentType,cached.finalUrl)
        val connection=URL(address).openConnection() as URLConnection
        connection.connectTimeout=12_000; connection.readTimeout=20_000
        connection.setRequestProperty("User-Agent","MyBrowser/3.0 (IndependentEngine)")
        connection.setRequestProperty("Accept","text/html,application/xhtml+xml,text/css,image/avif,image/webp,image/*,*/*;q=0.8")
        connection.setRequestProperty("Accept-Encoding","gzip")
        connection.setRequestProperty("Connection","keep-alive")
        if(connection is HttpURLConnection) { connection.instanceFollowRedirects=true; connection.requestMethod="GET"; connection.connect() }
        val stream=if(connection is HttpURLConnection && connection.responseCode>=400) connection.errorStream ?: throw java.io.IOException("HTTP "+connection.responseCode) else connection.getInputStream()
        val decoded=if(connection.contentEncoding.equals("gzip",true)) GZIPInputStream(stream) else stream
        val output=ByteArrayOutputStream()
        decoded.use { input ->
            val buffer=ByteArray(16*1024); var total=0
            while(true) { val count=input.read(buffer); if(count<0) break; total+=count; require(total<=maxBytes) { "Resource exceeds size limit" }; output.write(buffer,0,count) }
        }
        val bytes=output.toByteArray(); val type=connection.contentType.orEmpty(); val finalUrl=connection.url.toString()
        if(bytes.size<=2*1024*1024) cache[address]=CacheEntry(bytes,type,finalUrl,System.currentTimeMillis())
        return Triple(bytes,type,finalUrl)
    }
}
