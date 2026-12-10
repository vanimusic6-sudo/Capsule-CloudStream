package com.capsule.online

internal data class TmdbRequest(val url:String,val bearer:String)
internal object TmdbRules {
    fun normalize(raw:String):String {
        val value=raw.trim()
        return if(value.startsWith("Bearer ",ignoreCase=true))value.substring(7).trim() else value
    }
    private val v3=Regex("[a-fA-F0-9]{32}")
    private val v4=Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
    fun valid(raw:String):Boolean {
        val key=normalize(raw)
        return key.isEmpty()||(Rules.token(key)&&(v3.matches(key)||v4.matches(key)))
    }
    fun titleId(url:String,localRoot:String):Pair<String,Int>? {
        val prefix=listOf(localRoot,"https://www.themoviedb.org").firstOrNull{url.startsWith(it+"/")}?:return null
        val p=url.removePrefix(prefix+"/").split('/')
        if(p.size!=2||p[0] !in setOf("movie","tv"))return null
        val id=p[1].toIntOrNull()?.takeIf{it>0}?:return null
        return p[0] to id
    }
    fun request(path:String,params:Map<String,String>,raw:String):TmdbRequest {
        val key=normalize(raw)
        require(valid(key)&&key.isNotEmpty()){"Укажи собственный API Key или Read Access Token TMDB"}
        require(path.matches(Regex("[A-Za-z0-9_/]+"))&&!path.contains("//"))
        require(params.keys.all{it in setOf("language","page","query","include_adult","append_to_response","with_genres","sort_by","vote_count.gte")})
        val isV3=v3.matches(key)
        val url=VodRules.query("https://api.themoviedb.org/3/"+path,mapOf("language" to "ru-RU")+params+(if(isV3)mapOf("api_key" to key)else emptyMap()))
        return TmdbRequest(url,if(isV3)"" else key)
    }
}
