package com.capsule.online
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class PublicEpisode(val season:Int,val episode:Int,val name:String)
internal data class PublicTitle(val source:String,val id:String,val name:String,val year:Int?,val description:String?,val tmdb:Int?,val imdb:String?,val poster:String?=null,val episodes:List<PublicEpisode> = emptyList())
internal object PublicCatalog {
    private val gate=Mutex()
    private val cache=LinkedHashMap<String,Pair<Long,String>>()
    private val roots=setOf("api.tvmaze.com","www.wikidata.org")
    private val seeds=listOf("Q25188","Q13417189","Q127367","Q83495","Q172241","Q155653")
    private suspend fun read(url:String):String=gate.withLock{
        require(Rules.allowed(url,roots))
        val now=android.os.SystemClock.elapsedRealtime()
        val hit=cache[url]
        if(hit!=null&&now-hit.first<600_000)return@withLock hit.second
        try{
            val raw=fetch(url,"",4_000_000)
            if(cache.size>=16)cache.remove(cache.keys.first())
            cache[url]=now to raw
            raw
        }catch(x:CancellationException){throw x}
        catch(x:Exception){if(hit!=null&&now-hit.first<86_400_000)hit.second else throw x}
    }
    private fun JSONObject.str(k:String)=optString(k,"").takeIf{it.isNotBlank()&&it!="null"}
    private fun JSONArray.rows()=(0 until length()).mapNotNull{optJSONObject(it)}
    private fun wikiUrl(params:Map<String,String>)=VodRules.query("https://www.wikidata.org/w/api.php",mapOf("format" to "json","formatversion" to "2")+params)
    private fun mazeUrl(path:String,params:Map<String,String> = emptyMap())=VodRules.query("https://api.tvmaze.com/"+path,params)
    private fun JSONObject.claims(prop:String):List<Any> = optJSONObject("claims")?.optJSONArray(prop)?.rows().orEmpty().filter{it.optString("rank")!="deprecated"}.mapNotNull{it.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.opt("value")}
    private fun JSONObject.external(prop:String)=claims(prop).filterIsInstance<String>().distinct().singleOrNull()
    private fun entity(o:JSONObject,film:Boolean):PublicTitle? {
        val id=o.str("id")?.takeIf(PublicCatalogRules::wikiId)?:return null
        if(film&&o.claims("P31").filterIsInstance<JSONObject>().none{it.optString("id")=="Q11424"})return null
        fun label(group:String)=o.optJSONObject(group)?.let{g->g.optJSONObject("ru")?.str("value")?:g.optJSONObject("en")?.str("value")}
        val name=label("labels")?:return null
        val year=o.claims("P577").filterIsInstance<JSONObject>().mapNotNull{it.str("time")?.removePrefix("+")?.take(4)?.toIntOrNull()}.filter{it in 1880..2100}.minOrNull()
        return PublicTitle("wiki",id,name.take(300),year,label("descriptions")?.take(1000),o.external(if(film)"P4947" else "P4983")?.toIntOrNull()?.takeIf{it>0},o.external("P345")?.takeIf(PublicCatalogRules::imdbId))
    }
    private suspend fun entities(ids:List<String>,film:Boolean=true):List<PublicTitle> {
        val valid=ids.filter(PublicCatalogRules::wikiId).distinct().take(12)
        if(valid.isEmpty())return emptyList()
        val response=JSONObject(read(wikiUrl(mapOf("action" to "wbgetentities","ids" to valid.joinToString("|"),"props" to "labels|descriptions|claims","languages" to "ru|en"))))
        val group=response.optJSONObject("entities")?:error("Wikidata response missing")
        return valid.mapNotNull{group.optJSONObject(it)?.let{o->entity(o,film)}}
    }
    private suspend fun wikiIds(query:String):List<String> {
        val root=JSONObject(read(wikiUrl(mapOf("action" to "query","list" to "search","srnamespace" to "0","srlimit" to "12","srsearch" to query,"srprop" to ""))))
        return root.optJSONObject("query")?.optJSONArray("search")?.rows().orEmpty().mapNotNull{it.str("title")?.takeIf(PublicCatalogRules::wikiId)}
    }
    private fun maze(o:JSONObject,eps:List<PublicEpisode> = emptyList()):PublicTitle? {
        val id=o.optInt("id",0).takeIf{it>0}?:return null
        val name=o.str("name")?:return null
        val imdb=o.optJSONObject("externals")?.str("imdb")?.takeIf(PublicCatalogRules::imdbId)
        val poster=o.optJSONObject("image")?.str("medium")?.takeIf{Rules.allowed(it,setOf("static.tvmaze.com"))}
        return PublicTitle("maze",id.toString(),name.take(300),o.str("premiered")?.take(4)?.toIntOrNull(),null,null,imdb,poster,eps)
    }
    suspend fun home(kind:String,page:Int):List<PublicTitle> = if(kind=="movie"){
        if(page!=1)emptyList() else entities(seeds)
    }else {
        JSONArray(read(mazeUrl("shows",mapOf("page" to (page-1).coerceAtLeast(0).toString())))).rows().mapNotNull{maze(it)}.take(60)
    }
    suspend fun search(query:String):List<PublicTitle> = supervisorScope {
        suspend fun safe(block:suspend ()->List<PublicTitle>):List<PublicTitle> = try{block()}catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
        val films=async{safe{val q=PublicCatalogRules.wikiQuery(query);if(q==null)emptyList() else entities(wikiIds(q))}}
        val shows=async{safe{val q=PublicCatalogRules.searchText(query);if(q.isBlank())emptyList() else JSONArray(read(mazeUrl("search/shows",mapOf("q" to q)))).rows().mapNotNull{it.optJSONObject("show")?.let{show->maze(show)}}.take(20)}}
        films.await()+shows.await()
    }
    suspend fun detail(source:String,id:String):PublicTitle? { return when(source){
        "wiki" -> entities(listOf(id)).singleOrNull()
        "maze" -> {
            val n=PublicCatalogRules.mazeId(id)?:return null
            val o=JSONObject(read(mazeUrl("shows/$n",mapOf("embed" to "episodes"))))
            val eps=o.optJSONObject("_embedded")?.optJSONArray("episodes")?.rows().orEmpty().mapNotNull{
                val s=it.optInt("season",-1);val e=it.optInt("number",-1)
                if(s in 0..999&&e in 1..9999)PublicEpisode(s,e,it.str("name")?.take(200)?:"Episode $e")else null
            }.distinctBy{it.season to it.episode}.take(1500)
            val item=maze(o,eps)?:return null
            val matches=try{item.imdb?.let{imdb->entities(wikiIds("haswbstatement:P345="+imdb),false).filter{it.imdb==imdb&&it.tmdb!=null}}.orEmpty()}
                catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
            item.copy(tmdb=matches.singleOrNull()?.tmdb)
        }
        else -> null
    } }
    fun attribution(t:PublicTitle):String = if(t.source=="maze")"TVmaze — https://www.tvmaze.com/shows/"+t.id+" • CC BY-SA (https://creativecommons.org/licenses/by-sa/4.0/)" else "Wikidata — https://www.wikidata.org/wiki/"+t.id+" • CC0"
}
internal object OpenFilms {
    data class Film(val id:String,val title:String,val year:Int,val credit:String,val url:String,val quality:Int)
    val list=listOf(
        Film("bbb","Big Buck Bunny / Большой Бак Банни",2008,"© 2008 Blender Foundation — CC BY 3.0 — https://peach.blender.org/", "https://download.blender.org/demo/movies/BBB/bbb_sunflower_1080p_30fps_normal.mp4",1080),
        Film("tos","Tears of Steel / Слёзы стали",2012,"© Blender Foundation — CC BY 3.0 — https://mango.blender.org/", "https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov",720)
    )
    fun get(id:String)=list.firstOrNull{it.id==id}
}
