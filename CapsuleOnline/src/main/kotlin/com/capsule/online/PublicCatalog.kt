package com.capsule.online
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class PublicEpisode(val season:Int,val episode:Int,val name:String)
internal data class PublicTitle(val source:String,val id:String,val name:String,val year:Int?,val description:String?,val tmdb:Int?,val imdb:String?,val poster:String?=null,val episodes:List<PublicEpisode> = emptyList(),val genres:List<String> = emptyList(),val rating:Double?=null,val runtime:Int?=null,val article:String?=null,val imageFile:String?=null,val imageCredit:String?=null)
internal object PublicCatalog {
    private val gate=Mutex()
    private val cache=LinkedHashMap<String,Pair<Long,String>>()
    private val roots=setOf("api.tvmaze.com","www.wikidata.org","commons.wikimedia.org","ru.wikipedia.org","en.wikipedia.org")
    private val seeds=listOf("Q25188","Q13417189","Q127367","Q83495","Q172241","Q155653")
    private suspend fun read(url:String):String=gate.withLock{
        require(Rules.allowed(url,roots))
        val now=android.os.SystemClock.elapsedRealtime()
        val hit=cache[url]
        if(hit!=null&&now-hit.first<600_000)return@withLock hit.second
        try{
            val raw=try{fetch(url,"",4_000_000)}catch(x:HttpStatus){
                if(x.status!=429)throw x
                delay(1000)
                fetch(url,"",4_000_000)
            }
            if(cache.size>=24)cache.remove(cache.keys.first())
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
        val links=o.optJSONObject("sitelinks")
        val article=listOf("ru","en").firstNotNullOfOrNull{lang->links?.optJSONObject(lang+"wiki")?.str("title")?.let{lang+":"+it}}
        return PublicTitle("wiki",id,name.take(300),year,label("descriptions")?.take(1000),o.external(if(film)"P4947" else "P4983")?.toIntOrNull()?.takeIf{it>0},o.external("P345")?.takeIf(PublicCatalogRules::imdbId),article=article,imageFile=(o.external("P3383")?:o.external("P18"))?.takeIf(PublicCatalogRules::imageFile))
    }
    private suspend fun entities(ids:List<String>,film:Boolean=true):List<PublicTitle> {
        val valid=ids.filter(PublicCatalogRules::wikiId).distinct().take(12)
        if(valid.isEmpty())return emptyList()
        val response=JSONObject(read(wikiUrl(mapOf("action" to "wbgetentities","ids" to valid.joinToString("|"),"props" to "labels|descriptions|claims|sitelinks","languages" to "ru|en","sitefilter" to "ruwiki|enwiki"))))
        val group=response.optJSONObject("entities")?:error("Wikidata response missing")
        return valid.mapNotNull{group.optJSONObject(it)?.let{o->entity(o,film)}}
    }
    private suspend fun wikiIds(query:String,offset:Int=0):List<String> {
        val root=JSONObject(read(wikiUrl(mapOf("action" to "query","list" to "search","srnamespace" to "0","srlimit" to "12","sroffset" to offset.coerceIn(0,6000).toString(),"srsearch" to query,"srprop" to ""))))
        return root.optJSONObject("query")?.optJSONArray("search")?.rows().orEmpty().mapNotNull{it.str("title")?.takeIf(PublicCatalogRules::wikiId)}
    }
    private fun maze(o:JSONObject,eps:List<PublicEpisode> = emptyList()):PublicTitle? {
        val id=o.optInt("id",0).takeIf{it>0}?:return null
        val name=o.str("name")?:return null
        val imdb=o.optJSONObject("externals")?.str("imdb")?.takeIf(PublicCatalogRules::imdbId)
        val poster=o.optJSONObject("image")?.str("medium")?.takeIf{Rules.allowed(it,setOf("static.tvmaze.com"))}
        val genres=o.optJSONArray("genres")?.let{a->(0 until a.length()).mapNotNull{i->a.optString(i).takeIf{it.isNotBlank()}}}.orEmpty()
        val rating=o.optJSONObject("rating")?.optDouble("average",Double.NaN)?.takeIf{it.isFinite()&&it in 0.0..10.0}
        return PublicTitle("maze",id.toString(),name.take(300),o.str("premiered")?.take(4)?.toIntOrNull(),null,null,imdb,poster,eps,genres,rating,o.optInt("averageRuntime",0).takeIf{it in 1..1000})
    }
    suspend fun home(section:Section,page:Int):List<PublicTitle> = if(section.kind=="movie"){
        val ids=wikiIds(CatalogSections.movieQuery(section),CatalogSections.pageOffset(page,12))
        val rows=entities(ids)
        // The Wikidata index is not a rating chart. Never claim its relevance order is popularity.
        withImages(rows)
    }else {
        val all=try{JSONArray(read(mazeUrl("shows",mapOf("page" to (page-1).coerceAtLeast(0).toString())))).rows().mapNotNull{maze(it)}}
        catch(x:HttpStatus){if(x.status==404)emptyList() else throw x}
        val filtered=all.filter{section.genre==null||section.genre in it.genres}
        if(section.ranked)filtered.filter{it.rating!=null}.sortedByDescending{it.rating}
        else filtered
    }
    private suspend fun withImages(items:List<PublicTitle>):List<PublicTitle> {
        val names=items.mapNotNull{it.imageFile}.distinct().take(12)
        if(names.isEmpty())return items
        val images=try{
            val url=VodRules.query("https://commons.wikimedia.org/w/api.php",mapOf("action" to "query","format" to "json","formatversion" to "2","prop" to "imageinfo","iiprop" to "url|extmetadata|mime","iiurlwidth" to "400","titles" to names.joinToString("|"){"File:"+it}))
            val pages=JSONObject(read(url)).optJSONObject("query")?.optJSONArray("pages")?.rows().orEmpty()
            pages.mapNotNull{p->
                val file=p.str("title")?.removePrefix("File:")?:return@mapNotNull null
                val info=p.optJSONArray("imageinfo")?.optJSONObject(0)?:return@mapNotNull null
                val ext=info.optJSONObject("extmetadata")?:return@mapNotNull null
                val license=ext.optJSONObject("LicenseShortName")?.str("value")?:return@mapNotNull null
                if(!PublicCatalogRules.freeImageLicense(license))return@mapNotNull null
                val thumb=info.str("thumburl")?.takeIf{Rules.allowed(it,setOf("upload.wikimedia.org"))}?:return@mapNotNull null
                val source=info.str("descriptionurl")?.takeIf{Rules.allowed(it,setOf("commons.wikimedia.org"))}?:return@mapNotNull null
                if(info.str("mime") !in setOf("image/jpeg","image/png","image/webp"))return@mapNotNull null
                file.replace('_',' ') to (thumb to ("Wikimedia Commons • "+license+" • "+source))
            }.toMap()
        }catch(x:CancellationException){throw x}catch(_:Exception){emptyMap()}
        return items.map{t->images[t.imageFile?.replace('_',' ')]?.let{t.copy(poster=it.first,imageCredit=it.second)}?:t}
    }
    private suspend fun article(t:PublicTitle):PublicTitle {
        val parts=t.article?.split(':',limit=2)?:return t
        if(parts.size!=2||parts[0] !in setOf("ru","en")||parts[1].length>300)return t
        return try{
            val host=parts[0]+".wikipedia.org"
            val url=VodRules.query("https://"+host+"/w/api.php",mapOf("action" to "query","format" to "json","formatversion" to "2","prop" to "extracts","exintro" to "1","explaintext" to "1","exchars" to "1000","redirects" to "1","titles" to parts[1]))
            val page=JSONObject(read(url)).optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0)
            val extract=page?.str("extract")?.take(1200)?:return t
            val source="https://"+host+"/wiki/"+java.net.URLEncoder.encode(parts[1].replace(' ','_'),"UTF-8")
            t.copy(description=extract+"\nWikipedia • CC BY-SA 4.0 • "+source+" • https://creativecommons.org/licenses/by-sa/4.0/")
        }catch(x:CancellationException){throw x}catch(_:Exception){t}
    }
    suspend fun byTmdb(kind:String,id:Int):PublicTitle? {
        if(id<=0||kind !in setOf("movie","tv"))return null
        val prop=if(kind=="movie")"P4947" else "P4983"
        val matches=entities(wikiIds("haswbstatement:"+prop+"="+id),kind=="movie").filter{it.tmdb==id}
        val item=matches.singleOrNull()?:return null
        if(kind=="movie")return article(withImages(listOf(item)).single())
        val imdb=item.imdb?:return null
        val result=JSONObject(read(mazeUrl("lookup/shows",mapOf("imdb" to imdb))))
        val maze=maze(result)?:return null
        if(maze.imdb!=imdb)return null
        return detail("maze",maze.id)?.copy(tmdb=id)
    }
    suspend fun search(query:String):List<PublicTitle> = supervisorScope {
        suspend fun safe(block:suspend ()->List<PublicTitle>):List<PublicTitle> = try{block()}catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
        val films=async{safe{val q=PublicCatalogRules.wikiQuery(query);if(q==null)emptyList() else withImages(entities(wikiIds(q)))}}
        val shows=async{safe{val q=PublicCatalogRules.searchText(query);if(q.isBlank())emptyList() else JSONArray(read(mazeUrl("search/shows",mapOf("q" to q)))).rows().mapNotNull{it.optJSONObject("show")?.let{show->maze(show)}}.take(20)}}
        films.await()+shows.await()
    }
    suspend fun detail(source:String,id:String):PublicTitle? { return when(source){
        "wiki" -> entities(listOf(id)).singleOrNull()?.let{article(withImages(listOf(it)).single())}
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
    fun attribution(t:PublicTitle):String = listOfNotNull(if(t.source=="maze")"TVmaze — https://www.tvmaze.com/shows/"+t.id+" • CC BY-SA (https://creativecommons.org/licenses/by-sa/4.0/)" else "Wikidata — https://www.wikidata.org/wiki/"+t.id+" • CC0",t.imageCredit).joinToString("\n")
}
internal object OpenFilms {
    data class Film(val id:String,val title:String,val year:Int,val credit:String,val url:String,val quality:Int)
    val list=listOf(
        Film("bbb","Big Buck Bunny / Большой Бак Банни",2008,"© 2008 Blender Foundation — CC BY 3.0 — https://peach.blender.org/", "https://download.blender.org/demo/movies/BBB/bbb_sunflower_1080p_30fps_normal.mp4",1080),
        Film("tos","Tears of Steel / Слёзы стали",2012,"© Blender Foundation — CC BY 3.0 — https://mango.blender.org/", "https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov",720)
    )
    fun get(id:String)=list.firstOrNull{it.id==id}
}
