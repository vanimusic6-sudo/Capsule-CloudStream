package com.capsule.online

import org.json.JSONObject
internal object SeedCatalog {
    private val root by lazy {
        JSONObject(String(android.util.Base64.decode(SeedData.encoded,android.util.Base64.DEFAULT),Charsets.UTF_8))
    }
    fun page(section:String):List<PublicTitle> {
        val a=root.optJSONArray(section)?:return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val o=a.optJSONObject(i)?:return@mapNotNull null
            val source=o.optString("source")
            val id=o.optString("id")
            if(source=="wiki"&&!PublicCatalogRules.wikiId(id)||source=="maze"&&PublicCatalogRules.mazeId(id)==null||source !in setOf("wiki","maze"))return@mapNotNull null
            val title=o.optString("name").takeIf{it.isNotBlank()}?:return@mapNotNull null
            val poster=o.optString("poster").takeIf{Rules.allowed(it,setOf("static.tvmaze.com"))}
            PublicTitle(source,id,title,o.optInt("year",0).takeIf{it>0},null,null,null,poster)
        }
    }
}
