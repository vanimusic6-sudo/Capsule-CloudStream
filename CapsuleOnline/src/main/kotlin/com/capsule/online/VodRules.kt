package com.capsule.online

import java.net.URI
import java.net.URLEncoder

internal data class VodConfig(val root:String,val token:String,val hosts:Set<String>)
internal object VodRules {
    fun root(value:String):Boolean {
        if(!Rules.endpoint(value)) return false
        val u=URI(value)
        return u.rawPath.isNullOrEmpty()
    }
    private fun enc(s:String)=URLEncoder.encode(s,"UTF-8")
    fun query(url:String,params:Map<String,String>):String {
        if(params.isEmpty()) return url
        val uri=URI(url)
        val names=params.keys.map{it.lowercase(java.util.Locale.ROOT)}.toSet()
        val old=uri.rawQuery.orEmpty().split('&').filter{it.isNotBlank()&&parameterName(it) !in names}
        val encoded=params.entries.map{enc(it.key)+"="+enc(it.value)}
        return url.substringBefore('?')+"?"+(old+encoded).joinToString("&")
    }
    private fun parameterName(part:String):String? = runCatching {
        java.net.URLDecoder.decode(part.substringBefore('='),"UTF-8").lowercase(java.util.Locale.ROOT)
    }.getOrNull()
    fun route(root:String,raw:String):String? {
        if(!root(root)||raw.length>8192||raw.any{it.isISOControl()||it.isWhitespace()||it=='\\'}) return null
        val u=runCatching{URI(root+"/").resolve(raw)}.getOrNull()?:return null
        val path=u.rawPath?:return null
        if(!path.matches(Regex("/lite/[A-Za-z0-9_/-]+"))||path.split('/').any{it==".."||it=="."})return null
        if(Rules.host(u.toString())!=Rules.host(root))return null
        // Strip user credential fields supplied by remote links; only the configured token is sent.
        val parts=u.rawQuery.orEmpty().split('&').filter{it.isNotBlank()}
        val keep=parts.filter { rawPart ->
            val name=parameterName(rawPart)
            name!=null && name !in setOf("token","account_email","uid","nws_id","box_mac","rjson","aesgcmkey","lcrqpasswd","accspasswd","profile_id")
        }
        return root+path+(if(keep.isEmpty())"" else "?"+keep.joinToString("&"))
    }
    fun denied(accsdb:Boolean,blocked:Boolean,error:Any?,code:Int):Boolean =
        accsdb||blocked||code>=300||when(error){
            null,false -> false
            is String -> error.isNotBlank()&&error!="null"&&error!="false"
            is Number -> error.toDouble()!=0.0
            else -> error.toString()!="null"
        }
    fun accountAction(root:String,raw:String):String? {
        if(!root(root)||raw.length>2048)return null
        val host=Rules.host(raw)?:return null
        val origin=Rules.host(root)?:return null
        // Only the configured service origin or the official Skaz account origin.
        if(host!=origin&&!(origin.endsWith(".skaz.tv")&&host=="skaz.tv"))return null
        val uri=URI(raw)
        val path=uri.rawPath.orEmpty()
        if(path.isEmpty()||path=="/"||path.startsWith("/lite/")||path.startsWith("/rch/")||path=="/lifeevents")return null
        if(path.contains('%')||path.contains("//")||path.split('/').any{it=="."||it==".."})return null
        // Reject redirect parameters; only operator-issued browser actions are supported.
        val forbidden=setOf("redirect","redirect_uri","return","return_to","returnurl","next","target","callback","url")
        if(uri.rawQuery.orEmpty().split('&').filter{it.isNotBlank()}.any{parameterName(it)==null||parameterName(it) in forbidden})return null
        return raw
    }
    fun httpMessage(status:Int):String=when(status) {
        401,403 -> "доступ отклонён; проверь подписку и пользовательский токен"
        404 -> "маршрут API недоступен"
        429 -> "лимит запросов; повтори позже"
        in 300..399 -> "перенаправление запрещено; проверь адрес сервера"
        in 500..599 -> "ошибка сервера"
        else -> "HTTP "+status
    }
    fun quality(value:String):Int {
        val v=value.lowercase()
        if(v.contains("4k")||v.contains("uhd"))return 2160
        return Regex("""(?<!\d)(2160|1440|1080|720|576|540|480|360|240)(?!\d)""").find(v)?.value?.toIntOrNull()?:0
    }
    fun streamAllowed(config:VodConfig,url:String):Boolean {
        if(!Rules.allowed(url,config.hosts))return false
        val u=URI(url)
        if(Rules.host(url)==Rules.host(config.root)&&
            (u.rawPath.orEmpty().startsWith("/lite/")||u.rawPath=="/lifeevents"))return false
        val sensitive=setOf("account_email","uid","nws_id","box_mac","aesgcmkey","lcrqpasswd","accspasswd")
        for(part in u.rawQuery.orEmpty().split('&').filter{it.isNotBlank()}) {
            val name=parameterName(part)?:return false
            if(name in sensitive)return false
            val value=runCatching{java.net.URLDecoder.decode(part.substringAfter('=',""),"UTF-8")}.getOrNull()?:return false
            if(config.token.isNotBlank()&&value==config.token)return false
        }
        return true
    }
    fun sourceRank(name:String,series:Boolean):Int {
        val n=Rules.norm(name)
        val order=if(series) listOf("alloha","rezka","vibix","filmix") else listOf("alloha","rezka","mirkino","filmix")
        return order.indexOfFirst{n.contains(it)}.let{if(it<0)order.size else it}
    }
}
