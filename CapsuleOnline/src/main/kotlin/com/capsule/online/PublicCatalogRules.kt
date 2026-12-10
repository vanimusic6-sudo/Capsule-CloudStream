package com.capsule.online
internal object PublicCatalogRules {
    fun imageFile(raw:String)=raw.length in 1..220&&raw.none{it.isISOControl()||it in "|#<>/\\"}&&raw.substringAfterLast('.').lowercase() in setOf("jpg","jpeg","png","webp")
    fun freeImageLicense(raw:String)=raw in setOf("Public domain","CC0","CC0 1.0","PDM")
    fun wikiId(id:String)=id.matches(Regex("Q[1-9][0-9]{0,11}"))
    fun mazeId(id:String)=id.toIntOrNull()?.takeIf{it>0&&it.toString()==id}
    fun imdbId(id:String)=id.matches(Regex("tt[0-9]{5,12}"))
    fun searchText(raw:String)=raw.take(160).replace(Regex("[^\\p{L}\\p{N}\\s'-]")," ").replace(Regex("\\s+")," ").trim()
    fun wikiQuery(raw:String):String?=searchText(raw).takeIf{it.isNotBlank()}?.let{"haswbstatement:P31=Q11424 "+it}
    fun titleRoute(root:String,url:String):Pair<String,String>? {
        if(!url.startsWith(root+"/"))return null
        val p=url.removePrefix(root+"/").split('/')
        if(p.size!=2)return null
        return when(p[0]){
            "wiki" -> p[0] to p[1].takeIf(::wikiId).orEmpty()
            "maze" -> p[0] to (mazeId(p[1])?.toString().orEmpty())
            "open" -> p[0] to p[1].takeIf{it in setOf("bbb","tos")}.orEmpty()
            else -> null
        }?.takeIf{it.second.isNotBlank()}
    }
}
