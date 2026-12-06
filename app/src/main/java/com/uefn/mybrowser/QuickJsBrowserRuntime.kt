package com.uefn.mybrowser

import app.cash.quickjs.QuickJs
import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors

interface BrowserNativeBridge { fun invoke(op:String, id:String, name:String, value:String):String }

/** Standalone ECMAScript runtime. DOM and rendering remain owned by this browser. */
object QuickJsBrowserRuntime {
    private data class State(val js:QuickJs,val bridge:Bridge)
    private val states=IdentityHashMap<BrowserDocument,State>()
    private val executor=Executors.newSingleThreadExecutor { Thread(it,"MyBrowser-JS").apply{isDaemon=true} }
    private val inside=ThreadLocal.withInitial{false}

    fun execute(source:String,doc:BrowserDocument,url:String="") {
        if(source.isBlank() || source.length>2_000_000)return
        run {
            val s=states[doc] ?: create(doc,url).also{states[doc]=it}
            s.js.evaluate(source)
            s.js.evaluate("window.__flushTasks()")
        }
    }
    fun dispatchEvent(doc:BrowserDocument,target:DomElement,type:String)=run {
        states[doc]?.let { s ->
            s.js.evaluate("window.__dispatchEvent("+s.bridge.id(target)+","+JSONObject.quote(type)+")")
            s.js.evaluate("window.__flushTasks()")
        }
    }
    fun release(doc:BrowserDocument)=run { states.remove(doc)?.js?.close() }

    private fun create(doc:BrowserDocument,url:String):State {
        val bridge=Bridge(doc,url); val js=QuickJs.create()
        try { js.set("BrowserNative",BrowserNativeBridge::class.java,bridge); js.evaluate(BOOTSTRAP) }
        catch(t:Throwable){js.close();throw t}
        return State(js,bridge)
    }
    private fun <T> run(block:()->T):T {
        if(inside.get())return block()
        return executor.submit(Callable { inside.set(true);try{block()}finally{inside.set(false)} }).get()
    }

    private class Bridge(private val doc:BrowserDocument,private val url:String):BrowserNativeBridge {
        private val ids=IdentityHashMap<DomElement,Int>(); private val nodes=mutableMapOf<Int,DomElement>();private var next=1
        init {ids[doc.getDocumentElement()]=0;nodes[0]=doc.getDocumentElement()}
        fun id(e:DomElement)=ids[e]?:next++.also{ids[e]=it;nodes[it]=e}
        private fun node(s:String)=nodes[s.toIntOrNull()?:-1]
        override fun invoke(op:String,id:String,name:String,value:String):String=try{
            val a=try{JSONArray(value)}catch(_:Exception){JSONArray()}
            val out:Any?=when(op){
                "doc"->when(name){"body"->doc.body;"documentElement"->doc.getDocumentElement();"title"->doc.title;"URL","documentURI"->url;"readyState"->"complete";else->null}
                "docCall"->{val q=a.optString(0);when(name){"getElementById"->doc.getElementById(q);"querySelector"->doc.querySelector(q);"querySelectorAll"->doc.querySelectorAll(q);"getElementsByTagName"->doc.getElementsByTagName(q);"getElementsByClassName"->doc.getElementsByClassName(q);"createElement"->doc.createElement(q);"createTextNode"->doc.createTextNode(q);else->null}}
                "get"->node(id)?.let{get(it,name)}
                "set"->node(id)?.let{set(it,name,parse(value));true}?:false
                "call"->node(id)?.let{call(it,name,a)}
                else->null
            }
            encode(out)
        }catch(t:Throwable){JSONObject().put("value",JSONObject.NULL).toString()}
        private fun get(e:DomElement,k:String):Any?=when(k){
            "tagName","nodeName"->e.tagName.uppercase();"localName"->e.tagName;"nodeType"->if(e.tagName=="#text")3 else 1
            "textContent","innerText"->e.getTextContent();"innerHTML"->e.children.joinToString(""){it.serialize()};"outerHTML"->e.serialize()
            "id"->e.getAttribute("id").orEmpty();"className"->e.getAttribute("class").orEmpty()
            "value","name","type","href","src","alt","title","placeholder"->e.getAttribute(k).orEmpty()
            "checked","disabled","selected","required"->e.hasAttribute(k)
            "children","childNodes"->e.children;"parentNode","parentElement"->e.parentElement
            "firstChild"->e.children.firstOrNull();"lastChild"->e.children.lastOrNull()
            else->e.getAttribute(k)
        }
        private fun set(e:DomElement,k:String,v:Any?){val s=v?.toString().orEmpty();when(k){
            "textContent","innerText"->e.setTextContent(s);"innerHTML"->{e.removeChildren();HtmlEngine.parseFragment(s).forEach(e::appendChild)}
            "className"->e.setAttribute("class",s);"checked","disabled","selected","required"->if(v==true)e.setAttribute(k,"")else e.removeAttribute(k)
            else->e.setAttribute(k,s)
        }}
        private fun call(e:DomElement,m:String,a:JSONArray):Any?{
            fun arg(i:Int):Any?{val v=a.opt(i);return if(v is JSONObject&&v.has("__node"))node(v.optString("__node"))else v}
            val c=arg(0) as? DomElement
            return when(m){
                "appendChild"->c?.let(e::appendChild);"insertBefore"->c?.let{e.insertBefore(it,arg(1) as? DomElement)};"removeChild"->c?.let(e::removeChild)
                "remove"->{e.remove();null};"setAttribute"->{e.setAttribute(a.optString(0),a.optString(1));null}
                "getAttribute"->e.getAttribute(a.optString(0));"hasAttribute"->e.hasAttribute(a.optString(0));"removeAttribute"->{e.removeAttribute(a.optString(0));null}
                "matches"->CssEngine.matches(e,a.optString(0));"querySelector"->e.descendants().firstOrNull{CssEngine.matches(it,a.optString(0))}
                "querySelectorAll"->e.descendants().filter{CssEngine.matches(it,a.optString(0))}.toList();else->null
            }
        }
        private fun parse(s:String):Any?=try{val v=org.json.JSONTokener(s).nextValue();if(v is JSONObject&&v.has("__node"))node(v.optString("__node"))else if(v==JSONObject.NULL)null else v}catch(_:Exception){s}
        private fun encode(v:Any?):String{
            fun cv(x:Any?):Any=when(x){is DomElement->JSONObject().put("__node",id(x));is List<*>->JSONArray().also{a->x.forEach{a.put(cv(it))}};null->JSONObject.NULL;else->x}
            return JSONObject().put("value",cv(v)).toString()
        }
    }

    private val BOOTSTRAP = """
(function(){
 const cache=new Map(),listeners=new Map(),tasks=[];
 const unwrap=v=>{if(Array.isArray(v))return v.map(unwrap);if(v&&typeof v==='object'){if(v.__node!==undefined)return node(v.__node);const o={};Object.keys(v).forEach(k=>o[k]=unwrap(v[k]));return o;}return v;};
 const dec=s=>unwrap(JSON.parse(s).value),inv=(op,id,n,v)=>BrowserNative.invoke(op,String(id),String(n||''),v||''),enc=a=>JSON.stringify(a.map(x=>x&&x.__nodeId!==undefined?{__node:x.__nodeId}:x));
 const listen=(id,t,f)=>{const k=id+':'+t;if(!listeners.has(k))listeners.set(k,[]);listeners.get(k).push(f);};
 function node(id){if(id==null)return null;id=Number(id);if(cache.has(id))return cache.get(id);const p=new Proxy({__nodeId:id},{get(_,k){
  if(k==='__nodeId')return id;if(k==='addEventListener')return(t,f)=>listen(id,t,f);if(k==='dispatchEvent')return e=>window.__dispatchEvent(id,e.type);
  const ms=['appendChild','insertBefore','removeChild','remove','setAttribute','getAttribute','hasAttribute','removeAttribute','matches','querySelector','querySelectorAll'];
  if(ms.includes(String(k)))return(...a)=>dec(inv('call',id,String(k),enc(a)));
  return dec(inv('get',id,String(k),''));
 },set(_,k,v){inv('set',id,String(k),JSON.stringify(v));return true;}});cache.set(id,p);return p;}
 const document={getElementById:x=>dec(inv('docCall',0,'getElementById',enc([x]))),querySelector:x=>dec(inv('docCall',0,'querySelector',enc([x]))),
 querySelectorAll:x=>dec(inv('docCall',0,'querySelectorAll',enc([x]))),getElementsByTagName:x=>dec(inv('docCall',0,'getElementsByTagName',enc([x]))),
 getElementsByClassName:x=>dec(inv('docCall',0,'getElementsByClassName',enc([x]))),createElement:x=>dec(inv('docCall',0,'createElement',enc([x]))),
 createTextNode:x=>dec(inv('docCall',0,'createTextNode',enc([x]))),addEventListener:(t,f)=>listen(0,t,f)};
 for(const k of ['body','documentElement','title','URL','documentURI','readyState'])Object.defineProperty(document,k,{get:()=>dec(inv('doc',0,k,''))});
 globalThis.document=document;globalThis.window=globalThis;globalThis.self=globalThis;
 globalThis.navigator={userAgent:'Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 MyBrowser/3.0',language:'ja-JP',onLine:true};
 globalThis.location={href:document.URL,assign:()=>{},replace:()=>{},reload:()=>{}};
 globalThis.console={log:()=>{},info:()=>{},warn:()=>{},error:()=>{},debug:()=>{}};
 globalThis.location=globalThis.location||{href:document.URL,assign:()=>{},replace:()=>{},reload:()=>{}};
 globalThis.setTimeout=(f,d,...a)=>{tasks.push(()=>f(...a));return tasks.length;};globalThis.setInterval=setTimeout;
 globalThis.clearTimeout=globalThis.clearInterval=()=>{};globalThis.queueMicrotask=f=>tasks.push(f);
 globalThis.requestAnimationFrame=f=>{tasks.push(()=>f(Date.now()));return tasks.length;};globalThis.cancelAnimationFrame=()=>{};
 globalThis.__flushTasks=()=>{let n=0;while(tasks.length&&n++<20)tasks.splice(0).forEach(f=>{try{f();}catch(e){}});};
 globalThis.__dispatchEvent=(id,type)=>{const target=node(id),ev={type,target,currentTarget:target,defaultPrevented:false,preventDefault(){this.defaultPrevented=true;},stopPropagation(){this.stop=true;}};
 let cur=target,n=0;while(cur&&n++<64){ev.currentTarget=cur;(listeners.get(cur.__nodeId+':'+type)||[]).slice().forEach(f=>{try{f.call(cur,ev);}catch(e){}});if(ev.stop)break;cur=cur.parentElement;}return !ev.defaultPrevented;};
 globalThis.Event=class Event{constructor(type,o={}){this.type=type;this.bubbles=!!o.bubbles;this.cancelable=!!o.cancelable;this.defaultPrevented=false;}preventDefault(){if(this.cancelable)this.defaultPrevented=true;}stopPropagation(){this.stop=true;}};
 globalThis.CustomEvent=class CustomEvent extends Event{constructor(t,o={}){super(t,o);this.detail=o.detail;}};
 globalThis.MutationObserver=class MutationObserver{constructor(cb){this.cb=cb;}observe(){}disconnect(){}takeRecords(){return[];}};
 globalThis.ResizeObserver=globalThis.IntersectionObserver=MutationObserver;
 const storage=new Map();globalThis.localStorage=globalThis.sessionStorage={getItem:k=>storage.has(String(k))?storage.get(String(k)):null,setItem:(k,v)=>storage.set(String(k),String(v)),removeItem:k=>storage.delete(String(k)),clear:()=>storage.clear()};
 globalThis.getComputedStyle=e=>new Proxy({}, {get:(_,k)=>e.style[k]||''});
 globalThis.fetch=(input,o={})=>Promise.resolve(JSON.parse(inv('request',0,o.method||'GET',JSON.stringify({url:typeof input==='string'?input:input.url})))).then(r=>({ok:r.ok,status:r.status,url:r.url,text:()=>Promise.resolve(r.body),json:()=>Promise.resolve(JSON.parse(r.body)),headers:{get:()=>null},clone(){return this;}}));
 globalThis.XMLHttpRequest=class XMLHttpRequest{
  constructor(){this.readyState=0;this.status=0;this.responseText='';this.response=null;this.onreadystatechange=null;this.onload=null;this.onerror=null;}
  open(method,url,async=true){this._method=method;this._url=url;this._async=async;this.readyState=1;}
  setRequestHeader(){} getResponseHeader(){return null;}
  send(){try{const r=JSON.parse(inv('request',0,this._method||'GET',JSON.stringify({url:this._url})));this.status=r.status;this.responseText=r.body;this.response=this.responseText;this.readyState=4;if(this.onreadystatechange)this.onreadystatechange();if(this.onload)this.onload({target:this});}catch(e){if(this.onerror)this.onerror(e);}}
  abort(){}
 };
})();
""".trimIndent()
}
