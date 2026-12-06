package com.uefn.mybrowser

/** Project-owned JavaScript subset interpreter. No embedded JavaScript or browser engine. */
object BrowserScriptEngine {
    private data class T(val s:String,val k:Int)
    private object Undef
    private class Env(val parent:Env?=null) {
        val vars=linkedMapOf<String,Any?>()
        fun get(k:String):Any?=if(vars.containsKey(k))vars[k] else parent?.get(k) ?: if(k=="undefined") Undef else error("ReferenceError: $k")
        fun set(k:String,v:Any?){if(vars.containsKey(k)||parent==null)vars[k]=v else parent.set(k,v)}
    }
    private class Fn(val params:List<String>,val body:String,val env:Env)
    private class Native(val f:(List<Any?>)->Any?)
    private class Doc(val value:BrowserDocument)
    private class Win(val value:BrowserDocument)
    private class Ret(val value:Any?):RuntimeException()

    fun execute(source:String,document:BrowserDocument) {
        if(source.length>500_000)return
        val env=Env()
        env.vars["document"]=Doc(document);env.vars["window"]=Win(document)
        env.vars["console"]=mapOf("log" to Native{Undef},"warn" to Native{Undef},"error" to Native{Undef})
        env.vars["Math"]=mapOf("abs" to Native{kotlin.math.abs(num(it.firstOrNull()))},"floor" to Native{kotlin.math.floor(num(it.firstOrNull()))},"ceil" to Native{kotlin.math.ceil(num(it.firstOrNull()))},"round" to Native{kotlin.math.round(num(it.firstOrNull()))})
        Parser(Lexer(source).scan(),env).program()
    }
    private fun prop(o:Any?,k:String):Any?=when(o){
        is Doc->when(k){"title"->o.value.title;"body"->o.value.body;"documentElement"->o.value.getDocumentElement();"getElementById"->Native{ o.value.getElementById(str(it.firstOrNull())) };"querySelector"->Native{o.value.querySelector(str(it.firstOrNull()))};"querySelectorAll"->Native{o.value.querySelectorAll(str(it.firstOrNull()))};"getElementsByTagName"->Native{o.value.getElementsByTagName(str(it.firstOrNull()))};"getElementsByClassName"->Native{o.value.getElementsByClassName(str(it.firstOrNull()))};"getElementsByName"->Native{o.value.getElementsByName(str(it.firstOrNull()))};"createElement"->Native{o.value.createElement(str(it.firstOrNull()))};"createTextNode"->Native{o.value.createTextNode(str(it.firstOrNull()))};else->Undef}
        is Win->when(k){"document"->Doc(o.value);"window"->o;else->Undef}
        is DomElement->when(k){"tagName"->o.tagName.uppercase();"textContent","innerText"->o.getTextContent();"innerHTML"->o.getInnerHTML();"id","className"->o.getAttribute(if(k=="className")"class" else k).orEmpty();"children","childNodes"->o.children;"parentElement","parentNode"->o.parentElement?:Undef;"firstElementChild","firstChild"->o.children.firstOrNull()?:Undef;"lastElementChild","lastChild"->o.children.lastOrNull()?:Undef;"nextElementSibling","nextSibling"->o.parentElement?.children?.let{list->val n=list.indexOf(o);list.getOrNull(n+1)}?:Undef;"previousElementSibling","previousSibling"->o.parentElement?.children?.let{list->val n=list.indexOf(o);list.getOrNull(n-1)}?:Undef;"appendChild"->Native{(it.firstOrNull() as? DomElement)?.let(o::appendChild)};"insertBefore"->Native{if(it.isNotEmpty())o.insertBefore(it[0] as DomElement,it.getOrNull(1) as? DomElement)};"removeChild"->Native{(it.firstOrNull() as? DomElement)?.let(o::removeChild)};"remove"->Native{o.remove();Undef};"hasAttribute"->Native{o.hasAttribute(str(it.firstOrNull()))};"setAttribute"->Native{if(it.size>1)o.setAttribute(str(it[0]),str(it[1]));Undef};"getAttribute"->Native{o.getAttribute(str(it.firstOrNull()))?:null};"removeAttribute"->Native{o.removeAttribute(str(it.firstOrNull()));Undef};"querySelector"->Native{ o.descendants().firstOrNull{e->CssEngine.matches(e,str(it.firstOrNull()))} };"querySelectorAll"->Native{o.descendants().filter{e->CssEngine.matches(e,str(it.firstOrNull()))}.toList()};"getElementsByTagName"->Native{o.descendants().filter{e->e.tagName==str(it.firstOrNull()).lowercase()}.toList()};"getElementsByClassName"->Native{val cls=str(it.firstOrNull());o.descendants().filter{e->cls in e.getAttribute("class").orEmpty().split(Regex("\\s+"))}.toList()};else->o.getAttribute(k)?:Undef}
        is Map<*,*>->o[k]?:Undef
        is List<*>->when(k){"length"->o.size;"join"->Native{o.joinToString(str(it.firstOrNull()?:","),transform=::str)};"push"->Native{(o as? MutableList<Any?>)?.addAll(it);o.size};else->k.toIntOrNull()?.let(o::getOrNull)?:Undef}
        is String->if(k=="length")o.length else Undef
        else->Undef
    }
    @Suppress("UNCHECKED_CAST") private fun put(o:Any?,k:String,v:Any?){when(o){
        is Doc->if(k=="title")o.value.title=str(v)
        is DomElement->when(k){"textContent"->o.setTextContent(str(v));"innerHTML"->o.setInnerHTML(str(v));"id","className"->o.setAttribute(if(k=="className")"class" else k,str(v));else->o.setAttribute(k,str(v))}
        is MutableMap<*,*>->(o as MutableMap<String,Any?>)[k]=v
    }}
    private fun num(v:Any?):Double=when(v){null->0.0;Undef->Double.NaN;is Number->v.toDouble();is Boolean->if(v)1.0 else 0.0;else->str(v).toDoubleOrNull()?:Double.NaN}
    private fun str(v:Any?):String=when(v){null->"null";Undef->"undefined";is String->v;is DomElement->"[object HTMLElement]";is Map<*,*>->"[object Object]";else->v.toString()}
    private fun truth(v:Any?)=when(v){null,Undef,false->false;is Number->v.toDouble()!=0.0;is String->v.isNotEmpty();else->true}
    private fun bin(a:Any?,op:String,b:Any?):Any?=when(op){"+"->if(a is String||b is String)str(a)+str(b)else num(a)+num(b);"-"->num(a)-num(b);"*"->num(a)*num(b);"/"->num(a)/num(b);"==" ,"==="->a==b;"!=","!=="->a!=b;">"->num(a)>num(b);"<"->num(a)<num(b);">="->num(a)>=num(b);"<="->num(a)<=num(b);else->Undef}

    private class Lexer(private val s:String){
        fun scan():List<T>{
            val re=Regex("(?s)//[^\\n]*|/\\*.*?\\*/|\\s+|[A-Za-z_$][\\w$]*|[0-9]+(?:\\.[0-9]+)?|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|===|!==|==|!=|<=|>=|&&|\\|\\||\\+=|-=|\\*=|/=|.")
            return re.findAll(s).mapNotNull{m->val x=m.value;if(x.isBlank()||x.startsWith("//")||x.startsWith("/*"))null else T(x,when{ x.startsWith("\"")||x.startsWith("'")->2;x.first().isDigit()->1;x.first().isLetter()||x.first()=='_'||x.first()=='$'->0;else->3})}.toList()+T("<eof>",4)
        }
    }
    private class Parser(private val ts:List<T>,private val env:Env){
        var i=0;private fun at(s:String)=ts[i].s==s;private fun take()=ts[i++];private fun eat(vararg s:String)=if(ts[i].s in s){i++;true}else false
        private fun need(s:String){check(eat(s)){"SyntaxError: expected $s"}}
        private fun ident()=take().also{check(it.k==0){"Identifier expected"}}.s
        fun program(){var count=0;while(ts[i].k!=4){check(++count<10000){"Statement limit"};statement()}}
        private fun statement(){
            when{
                eat(";")->Unit
                eat("let","const","var")-> {val n=ident();val v=if(eat("="))expr()else Undef;env.vars[n]=v;eat(";")}
                eat("function")-> {val n=ident();val (ps,body)=functionBody();env.vars[n]=Fn(ps,body,env)}
                eat("return")->throw Ret(if(at(";")||at("}")||ts[i].k==4)Undef else expr())
                eat("if")-> {need("(");val c=expr();need(")");val y=blockSource();val n=if(eat("else"))blockSource()else null;if(truth(c))Parser(Lexer(y).scan(),env).program()else if(n!=null)Parser(Lexer(n).scan(),env).program()}
                eat("{")-> {val body=StringBuilder();var depth=1;while(depth>0&&ts[i].k!=4){val x=take();if(x.s=="{")depth++;if(x.s=="}")depth--;if(depth>0)body.append(if(x.k==2)"'${x.s}'" else x.s).append(' ')};Parser(Lexer(body.toString()).scan(),env).program()}
                else->{expr();eat(";")}
            }
        }
        private fun blockSource():String{if(!eat("{")){statement();return ""};val b=StringBuilder();var d=1;while(d>0&&ts[i].k!=4){val x=take();if(x.s=="{")d++;if(x.s=="}")d--;if(d>0)b.append(if(x.k==2)"'${x.s}'" else x.s).append(' ')};return b.toString()}
        private fun functionBody():Pair<List<String>,String>{need("(");val ps=mutableListOf<String>();if(!at(")")){do{ps+=ident()}while(eat(","))};need(")");return ps to blockSource()}
        private fun resolve(v:Any?):Any?=when(v){is Ref->env.get(v.name);is PropRef->prop(v.obj,v.key);else->v}
        private fun expr():Any?=assign()
        private fun assign():Any?{val left=logicOr();if(eat("=","+=","-=","*=","/=")){val op=ts[i-1].s;val v=resolve(assign());when(left){is Ref->env.set(left.name,if(op=="=")v else bin(env.get(left.name),op.dropLast(1),v));is PropRef->put(left.obj,left.key,if(op=="=")v else bin(prop(left.obj,left.key),op.dropLast(1),v))};return v};return left}
        private data class Ref(val name:String);private data class PropRef(val obj:Any?,val key:String)
        private fun logicOr():Any?{var a=logicAnd();while(eat("||")){val b=logicAnd();a=if(truth(resolve(a)))resolve(a) else resolve(b)};return a}
        private fun logicAnd():Any?{var a=equality();while(eat("&&")){val b=equality();a=if(truth(resolve(a)))resolve(b) else resolve(a)};return a}
        private fun equality():Any?{var a=compare();while(eat("==","!=","===","!==")){val o=ts[i-1].s;a=bin(resolve(a),o,resolve(compare()))};return a}
        private fun compare():Any?{var a=term();while(eat(">","<",">=","<=")){val o=ts[i-1].s;a=bin(resolve(a),o,resolve(term()))};return a}
        private fun term():Any?{var a=factor();while(eat("+","-")){val o=ts[i-1].s;a=bin(resolve(a),o,resolve(factor()))};return a}
        private fun factor():Any?{var a=unary();while(eat("*","/","%")){val o=ts[i-1].s;a=bin(a,o,factor())};return a}
        private fun unary():Any?{if(eat("!","-","+")){val o=ts[i-1].s;val v=resolve(unary());return when(o){"!"->!truth(v);"-"->-num(v);else->num(v)}};return postfix()}
        private fun postfix():Any?{
            var a=primary()
            while(true)when{
                eat(".")-> {val k=ident();a=PropRef(resolve(a),k)}
                eat("[")-> {val k=str(resolve(expr()));need("]");a=PropRef(resolve(a),k)}
                eat("(")-> {val args=mutableListOf<Any?>();if(!at(")")){do{args+=resolve(expr())}while(eat(","))};need(")");a=call(resolve(a),args)}
                else->return a
            }
        }
        private fun call(f:Any?,args:List<Any?>):Any?=when(f){
            is Native->f.f(args)
            is Fn->{val local=Env(f.env);f.params.forEachIndexed{n,k->local.vars[k]=args.getOrNull(n)?:Undef};try{Parser(Lexer(f.body).scan(),local).program();Undef}catch(r:Ret){r.value}}
            else->throw IllegalArgumentException("TypeError: not callable")
        }
        private fun primary():Any?{
            if(eat("(")){val a=expr();need(")");return a}
            if(eat("[")){val a=mutableListOf<Any?>();if(!at("]")){do{a+=resolve(expr())}while(eat(","))};need("]");return a}
            if(eat("{")){val a=linkedMapOf<String,Any?>();if(!at("}")){do{val k=take().s;need(":");a[k]=resolve(expr())}while(eat(","))};need("}");return a}
            if(eat("function")){val (p,b)=functionBody();return Fn(p,b,env)}
            val x=take();return when(x.k){0->when(x.s){"true"->true;"false"->false;"null"->null;"undefined"->Undef;else->Ref(x.s)};1->x.s.toDouble();2->x.s.substring(1,x.s.length-1);else->error("Unexpected token ${x.s}")}
        }
    }
}
