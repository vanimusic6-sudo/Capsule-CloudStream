package com.capsule.online

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

private fun JSONObject.s(k:String)=optString(k,"").takeIf{it.isNotBlank()&&it!="null"}
private fun JSONArray.rows()=(0 until length()).mapNotNull{optJSONObject(it)}
private data class Title(val kind:String,val id:Int,val name:String,val original:String,val year:Int,val language:String,val imdb:String)
private data class Source(val name:String,val url:String,val index:Int)
internal class LampacProvider(private val store:Store):MainAPI() {
    override var mainUrl="https://capsule.invalid/vod"
    override var name="Capsule Online"
    override var lang="ru"
    override val supportedTypes=setOf(TvType.Movie,TvType.TvSeries)
    override val hasMainPage=true
    override val mainPage=mainPageOf(*CatalogSections.all.map{it.key to it.label}.toTypedArray())
    private val library=CapsuleProvider(store)
    private val slots=Semaphore(4)
    private val resolveSlots=Semaphore(1)
    // Use the installed application's own public metadata API, not copied credentials.
    private val hostMetadata by lazy { object:TmdbProvider(){
        override var name="Capsule Online"
        override var lang="ru"
        override val useMetaLoadResponse=true
        override val supportedTypes=setOf(TvType.Movie,TvType.TvSeries)
    } }
    private fun ownKey()=runCatching{store.token()}.getOrDefault("")
    private fun customMetadata()=ownKey().isNotBlank()
    private suspend fun <T> metadataChoice(own:suspend ()->T,host:suspend ()->T):T {
        if(!customMetadata())return host()
        return try{own()}catch(x:CancellationException){throw x}catch(_:Exception){host()}
    }
    private val metadataCache=java.util.concurrent.ConcurrentHashMap<String,Pair<Long,JSONObject>>()
    private fun cfg()=store.vodConfig()
    private suspend fun fromCatalog(kind:String,id:Int,season:Int?,episode:Int?,callback:(ExtractorLink)->Unit):Boolean {
        val videos=try{store.authorizedVideos(kind,id,season,episode)}
        catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
        for(v in videos)callback(newExtractorLink(name,"Медиатека • "+v.voice,v.url){quality=v.quality})
        return videos.isNotEmpty()
    }
    private suspend fun playback(t:Title,season:Int?,episode:Int?,callback:(ExtractorLink)->Unit):Boolean {
        val local=fromCatalog(t.kind,t.id,season,episode,callback)
        val c=cfg()
        if(c==null){
            if(local)return true
            throw ErrorLoadingException("Нет подключённого авторизованного источника для этого фильма. Настрой HTTPS каталог или VOD-сервер.")
        }
        return try{emitLinks(c,t,season,episode,callback)||local}
        catch(x:CancellationException){throw x}
        catch(x:Exception){if(local)true else throw x}
    }
    private suspend fun tmdb(path:String,params:Map<String,String> = emptyMap()):JSONObject {
        val token=ownKey()
        check(token.isNotBlank()){"Открой настройки расширения Capsule Online и добавь ключ TMDB"}
        val key=store.settingsGeneration().toString()+":"+path+":"+params.toSortedMap()
        val now=android.os.SystemClock.elapsedRealtime()
        val previous=metadataCache[key]
        if(previous!=null&&now-previous.first<120_000)return previous.second
        return slots.withPermit{
            try{
                val result=tmdbFetch(path,params,token)
                if(metadataCache.size>=120)metadataCache.clear()
                metadataCache[key]=android.os.SystemClock.elapsedRealtime() to result
                result
            }catch(x:CancellationException){throw x}
            catch(x:Exception){if(previous!=null&&now-previous.first<1_800_000)previous.second else throw x}
        }
    }
    private fun card(o:JSONObject,kind:String):SearchResponse? {
        val id=o.optInt("id",0)
        val title=o.s(if(kind=="tv")"name" else "title")?:return null
        if(id<=0||o.optBoolean("adult",false))return null
        val url="$mainUrl/$kind/$id"
        val y=o.s(if(kind=="tv")"first_air_date" else "release_date")?.take(4)?.toIntOrNull()
        val poster=Rules.image(o.s("poster_path"),"w500")
        return if(kind=="tv")newTvSeriesSearchResponse(title,url){year=y;posterUrl=poster}
        else newMovieSearchResponse(title,url){year=y;posterUrl=poster}
    }
    private fun publicCard(t:PublicTitle):SearchResponse {
        val u=mainUrl+"/"+t.source+"/"+t.id
        return if(t.source=="maze")newTvSeriesSearchResponse(t.name,u){year=t.year;posterUrl=t.poster}
        else newMovieSearchResponse(t.name,u){year=t.year;posterUrl=t.poster}
    }
    private fun openCard(f:OpenFilms.Film)=newMovieSearchResponse(f.title,mainUrl+"/open/"+f.id){year=f.year}
    private suspend fun <T> fallback(block:suspend ()->T,onFailure:suspend ()->T):T =
        try{block()}catch(x:CancellationException){throw x}catch(_:Exception){onFailure()}catch(_:LinkageError){onFailure()}
    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse {
        if(request.data=="library"){
            val items=try{library.getMainPage(page,MainPageRequest("Личная медиатека","movies",false)).items.flatMap{it.list}+library.getMainPage(page,MainPageRequest("Личная медиатека","series",false)).items.flatMap{it.list}}
                catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
            val remapped=items.map{r->
                if(r.type==TvType.TvSeries)newTvSeriesSearchResponse(r.name,r.url){posterUrl=r.posterUrl;year=(r as? TvSeriesSearchResponse)?.year}
                else newMovieSearchResponse(r.name,r.url){posterUrl=r.posterUrl;year=(r as? MovieSearchResponse)?.year}
            }
            return newHomePageResponse(request,remapped,remapped.size>=20)
        }
        val section=CatalogSections.get(request.data)?:return newHomePageResponse(request,emptyList(),false)
        if(section.kind=="open")return newHomePageResponse(request,if(page==1)OpenFilms.list.map{openCard(it)}else emptyList(),false)
        val kind=section.kind
        val p=page.coerceIn(1,500)
        // The installed snapshot makes first launch independent of API reachability.
        // Native TMDB is still available for search/details and for subsequent pages.
        if(p==1){
            val seed=SeedCatalog.page(section.key)
            return newHomePageResponse(request,seed.map{publicCard(it)},seed.isNotEmpty()&&!section.ranked)
        }
        // Continue snapshot shelves on their original public source, not a different catalog.
        if(SeedCatalog.page(section.key).isNotEmpty()){
            val items=try{PublicCatalog.home(section,p).map{publicCard(it)}}catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
            return newHomePageResponse(request,items,items.isNotEmpty()&&p<500)
        }
        val result=fallback({
            if(section.tmdbGenre!=null&&!customMetadata())error("Use genre catalog")
            metadataChoice({
                val path=if(section.tmdbGenre!=null)"discover/"+kind else kind+"/"+(if(section.ranked)"top_rated" else "popular")
                val args=mutableMapOf("page" to p.toString())
                if(section.tmdbGenre!=null){args["with_genres"]=section.tmdbGenre.toString();args["sort_by"]="popularity.desc";args["include_adult"]="false"}
                val m=tmdb(path,args)
                val cards=(m.optJSONArray("results")?:JSONArray()).rows().mapNotNull{card(it,kind)}
                check(cards.isNotEmpty())
                newHomePageResponse(request,cards,p<m.optInt("total_pages",1).coerceAtMost(500))
            },{
                if(section.tmdbGenre!=null)error("Native genre API unavailable")
                val result=hostMetadata.getMainPage(p,request)
                val wanted=if(kind=="tv")TvType.TvSeries else TvType.Movie
                val rows=result.items.filter{row->row.list.any{it.type==wanted}}
                val items=(if(section.ranked)rows.getOrNull(1) else rows.firstOrNull())?.list.orEmpty().filter{it.type==wanted}
                check(items.isNotEmpty())
                newHomePageResponse(request,items,result.hasNext&&items.isNotEmpty())
            })
        },{
            // Do not fabricate a top-rated movie row from Wikidata relevance order.
            if(section.ranked&&kind=="movie")return@fallback newHomePageResponse(request,emptyList(),false)
            val items=try{PublicCatalog.home(section,p).map{publicCard(it)}}catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
            newHomePageResponse(request,items,items.isNotEmpty()&&p<500)
        })
        return result
    }
    override suspend fun search(query:String):List<SearchResponse> {
        val q=query.trim().take(300)
        if(q.isBlank())return emptyList()
        val open=OpenFilms.list.filter{it.title.contains(q,true)}.map{openCard(it)}
        val results=fallback({metadataChoice({
            coroutineScope { listOf("movie","tv").map{kind->async{
                (tmdb("search/$kind",mapOf("query" to q,"include_adult" to "false")).optJSONArray("results")?:JSONArray()).rows().mapNotNull{card(it,kind)}
            }}.awaitAll().flatten() }
        },{
            hostMetadata.search(q,1)?.items.orEmpty().filter{it.type==TvType.Movie||it.type==TvType.TvSeries}
        }).also{check(it.isNotEmpty())}},{emptyList()})
        val other=try{PublicCatalog.search(q).map{publicCard(it)}}catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
        // Deduplicate only matching title + year + media type, preserving TMDB's richer record.
        // Never merge different years or film/series based on title alone.
        return (open+results+other).distinctBy{r->
            val year=when(r){is MovieSearchResponse->r.year;is TvSeriesSearchResponse->r.year;else->null}
            if(year==null)r.url else Rules.norm(r.name)+"|"+year+"|"+r.type
        }.take(100)
    }
    private fun parseId(url:String):Pair<String,Int>? {
        return TmdbRules.titleId(url,mainUrl)
    }
    private suspend fun details(kind:String,id:Int)=tmdb("$kind/$id",mapOf("append_to_response" to "external_ids"))
    private fun title(o:JSONObject,kind:String,id:Int):Title {
        check(o.optInt("id")==id&&!o.optBoolean("adult",false))
        val n=o.s(if(kind=="tv")"name" else "title")?:error("TMDB title missing")
        return Title(kind,id,n,o.s(if(kind=="tv")"original_name" else "original_title")?:n,
            o.s(if(kind=="tv")"first_air_date" else "release_date")?.take(4)?.toIntOrNull()?:0,
            o.s("original_language").orEmpty(),o.optJSONObject("external_ids")?.s("imdb_id").orEmpty())
    }
    private fun metadata(r:LoadResponse,o:JSONObject,t:Title) {
        r.posterUrl=Rules.image(o.s("poster_path"),"w500")
        r.backgroundPosterUrl=Rules.image(o.s("backdrop_path"),"w1280")
        r.year=t.year.takeIf{it>0}
        r.plot=listOfNotNull(o.s("overview"),"Метаданные TMDB. Доступность видео проверяется при запуске.").joinToString("\n\n")
        r.tags=o.optJSONArray("genres")?.rows()?.mapNotNull{it.s("name")}
        r.duration=o.optInt("runtime",0).takeIf{it>0}
    }
    override suspend fun load(url:String):LoadResponse? {
        if(url.startsWith("https://capsule.invalid/")&&!url.startsWith(mainUrl+"/")){
            return library.load(url)?.apply{apiName=this@LampacProvider.name}
        }
        PublicCatalogRules.titleRoute(mainUrl,url)?.let{(source,key)->
            if(source=="open"){
                val film=OpenFilms.get(key)?:return null
                return newMovieLoadResponse(film.title,url,TvType.Movie,"open:"+film.id){year=film.year;plot=film.credit}
            }
            val t=PublicCatalog.detail(source,key)?:return null
            val credit=listOfNotNull(t.description,PublicCatalog.attribution(t),if(t.tmdb==null)"Нет однозначного идентификатора для поиска видео." else "Доступность видео зависит от подключённого авторизованного VOD-сервера.").joinToString("\n\n")
            if(source=="wiki")return newMovieLoadResponse(t.name,url,TvType.Movie,"public:wiki:"+key){year=t.year;plot=credit;posterUrl=t.poster}
            val eps=t.episodes.map{e->newEpisode("public:maze:"+key+":"+e.season+":"+e.episode,initializer={season=e.season;episode=e.episode;name=e.name},fix=false)}
            return newTvSeriesLoadResponse(t.name,url,TvType.TvSeries,eps){year=t.year;plot=credit;posterUrl=t.poster;tags=t.genres;duration=t.runtime}
        }
        val (kind,id)=parseId(url)?:return null
        return fallback({
            metadataChoice({loadCustom(url,kind,id)},{hostMetadata.load("https://www.themoviedb.org/$kind/$id")?.apply{apiName=this@LampacProvider.name}})?:error("TMDB details empty")
        },{
            val t=PublicCatalog.byTmdb(kind,id)?:throw ErrorLoadingException("Метаданные недоступны во всех каталогах")
            load(mainUrl+"/"+t.source+"/"+t.id)?:throw ErrorLoadingException("Карточка недоступна")
        })
    }
    private suspend fun loadCustom(url:String,kind:String,id:Int):LoadResponse {
        val o=details(kind,id)
        val t=title(o,kind,id)
        if(kind=="movie")return newMovieLoadResponse(t.name,url,TvType.Movie,"movie:$id"){metadata(this,o,t)}
        val seasons=(o.optJSONArray("seasons")?:JSONArray()).rows().map{it.optInt("season_number",-1)}.filter{it in 0..999}.distinct().take(40)
        val episodes=coroutineScope { seasons.map{s->async{
            try {
                (tmdb("tv/$id/season/$s").optJSONArray("episodes")?:JSONArray()).rows().take(200).mapNotNull{e->
                    val n=e.optInt("episode_number",0)
                    if(n !in 1..9999)null else newEpisode("tv:$id:$s:$n",initializer={season=s;episode=n;name=e.s("name");posterUrl=Rules.image(e.s("still_path"),"w500")},fix=false)
                }
            }catch(x:CancellationException){throw x}catch(_:Exception){emptyList()}
        }}.awaitAll().flatten() }.take(1000)
        return newTvSeriesLoadResponse(t.name,url,TvType.TvSeries,episodes){metadata(this,o,t)}
    }
    private fun fields(t:Title)=mapOf("id" to t.id.toString(),"tmdb_id" to t.id.toString(),"title" to t.name,"original_title" to t.original,"original_language" to t.language,"imdb_id" to t.imdb,"year" to t.year.toString(),"source" to "tmdb","external_ids" to "true","serial" to if(t.kind=="tv")"1" else "0")
    private suspend fun request(c:VodConfig,url:String,extra:Map<String,String> = emptyMap()):String {
        // No authentication sent to remote-provided hosts. Never follow redirects or challenges.
        val route=if(url==c.root+"/lifeevents")url else VodRules.route(c.root,url)?:error("Unsupported provider route")
        val args=extra+mapOf("rjson" to "true")+(if(c.token.isNotBlank())mapOf("token" to c.token) else emptyMap())
        return slots.withPermit { fetch(VodRules.query(route,args),"",512_000) }
    }
    private suspend fun sources(c:VodConfig,t:Title):List<Source> {
        val start=request(c,c.root+"/lite/events",fields(t)+mapOf("life" to "true"))
        var list=if(start.trimStart().startsWith("["))JSONArray(start) else JSONArray()
        if(!start.trimStart().startsWith("[")) {
            val first=JSONObject(start)
            AccessResponse.check(first,c.root)
            list=first.optJSONArray("online")?:JSONArray()
            val key=first.s("memkey")
            if(first.optBoolean("life",false)&&key!=null&&key.length<=512&&!first.optBoolean("ready",false)) {
                val deadline=android.os.SystemClock.elapsedRealtime()+23_000
                var seen=list.length()
                for(attempt in 0 until 30) {
                    if(android.os.SystemClock.elapsedRealtime()>=deadline)break
                    val next=try {
                        JSONObject(request(c,c.root+"/lifeevents",mapOf("memkey" to key,"seen" to seen.toString())))
                    } catch(x:CancellationException){throw x}catch(_:Exception){break}
                    AccessResponse.check(next,c.root)
                    val incoming=next.optJSONArray("online")
                    if(incoming!=null){list=incoming;seen=incoming.length()}
                    if(next.optBoolean("ready",false))break
                    delay(350)
                }
            }
            if(list.length()==0&&!first.optBoolean("accsdb",false)) {
                val fallback=request(c,c.root+"/lite/events",fields(t)+mapOf("life" to "false"))
                if(fallback.trimStart().startsWith("["))list=JSONArray(fallback)
                else AccessResponse.check(JSONObject(fallback),c.root)
            }
        }
        return list.rows().filter{it.optBoolean("show",true)&&!it.optBoolean("rch",false)}.mapNotNull{
            val u=it.s("url")?.let{u->VodRules.route(c.root,u)}?:return@mapNotNull null
            Source(it.s("balanser")?:it.s("name")?:"Источник",u,it.optInt("index",999))
        }.distinctBy{it.url}.sortedWith(compareBy<Source>{VodRules.sourceRank(it.name,t.kind=="tv")}.thenBy{it.index}).take(8)
    }
    private suspend fun resolve(c:VodConfig,t:Title,source:Source,season:Int?,episode:Int?):List<Video> {
        data class Task(val url:String,val extra:Map<String,String>,val voice:String,val depth:Int,val matched:Boolean=false)
        val queue=ArrayDeque<Task>()
        queue.add(Task(source.url,fields(t)+(if(season!=null)mapOf("s" to season.toString(),"e" to episode.toString()) else emptyMap()),"",0))
        val visited=mutableSetOf<String>()
        val videos=mutableListOf<Video>()
        fun push(raw:String?,voice:String,depth:Int,matched:Boolean=false) {
            val u=raw?.let{VodRules.route(c.root,it)}?:return
            if(depth<=3&&queue.size<16)queue.add(Task(u,emptyMap(),voice,depth,matched))
        }
        fun add(o:JSONObject,voice:String) {
            // Unsupported protected/header-dependent streams are skipped, never replay credentials to CDNs.
            if(o.optJSONObject("headers")?.length()?.let{it>0}==true)return
            val quality=o.optJSONObject("quality")
            if(quality!=null)for(k in quality.keys()) {
                val u=quality.s(k)?:continue
                if(VodRules.streamAllowed(c,u))videos.add(Video(u,VodRules.quality(k),voice))
            }
            for(direct in listOfNotNull(o.s("stream"),o.s("url")).distinct()){
                if(VodRules.streamAllowed(c,direct))videos.add(Video(direct,VodRules.quality(o.s("maxquality").orEmpty()),voice))
            }
        }
        while(queue.isNotEmpty()&&visited.size<10&&videos.size<40) {
            val task=queue.removeFirst()
            if(!visited.add(task.url+"|"+task.extra.toString()))continue
            val o=try{JSONObject(request(c,task.url,task.extra))}catch(x:CancellationException){throw x}catch(_:Exception){continue}
            AccessResponse.denial(o,c.root)?.let{throw it}
            if(o.optBoolean("rch",false))continue
            val rows=o.optJSONArray("data")?.rows()
            if(rows==null) {
                val method=o.s("method")
                if(method=="play"&&(episode==null||task.matched)) add(o,task.voice.ifBlank{source.name})
                else if(method in setOf("call","link")&&(episode==null||task.matched))push(o.s("url"),task.voice,task.depth+1,task.matched)
                continue
            }
            for(v in (o.optJSONArray("voice")?:JSONArray()).rows().take(8)) {
                if(!v.optBoolean("active",false))push(v.s("url"),v.s("name")?:task.voice,task.depth+1)
            }
            for(row in rows.take(250)) {
                val type=o.s("type")
                val voice=row.s("voice_name")?:row.s("translate")?:row.s("details")?:task.voice.ifBlank{source.name}
                if(type=="season") {
                    if(season!=null&&row.optInt("id",-1)==season)push(row.s("url"),voice,task.depth+1)
                    continue
                }
                val matched=episode==null&&type=="movie"||episode!=null&&type=="episode"&&row.optInt("s",-1)==season&&row.optInt("e",-1)==episode
                if(!matched)continue
                val method=row.s("method")
                if(method=="play") {
                    add(row,voice)
                    if(row.s("stream")!=null)push(row.s("stream"),voice,task.depth+1,true)
                } else if(method in setOf("link","call"))push(row.s("url"),voice,task.depth+1,true)
            }
        }
        return Rules.sorted(videos).take(30)
    }
    override suspend fun loadLinks(data:String,isCasting:Boolean,subtitleCallback:(SubtitleFile)->Unit,callback:(ExtractorLink)->Unit):Boolean = resolveSlots.withPermit {
        if(data.length>4096)return@withPermit false
        val parts=data.split(':')
        if(parts.size in listOf(1,3)&&Rules.id(parts[0])&&parts[0] !in setOf("movie","tv","public","open")){
            return@withPermit library.loadLinks(data,isCasting,subtitleCallback,callback)
        }
        if(data.startsWith("open:")){
            val f=OpenFilms.get(data.removePrefix("open:"))?:return@withPermit false
            callback(newExtractorLink(name,"Blender • "+f.title,f.url){quality=f.quality})
            return@withPermit true
        }
        if(isCasting)return@withPermit false
        if(data.startsWith("public:")){
            val parts=data.split(':')
            if(parts.size!=3&&parts.size!=5)return@withPermit false
            val source=parts[1];val key=parts[2]
            if(source=="wiki"&&parts.size!=3||source=="maze"&&parts.size!=5||source !in setOf("wiki","maze"))return@withPermit false
            if(source=="wiki"&&!PublicCatalogRules.wikiId(key)||source=="maze"&&PublicCatalogRules.mazeId(key)==null)return@withPermit false
            val season=parts.getOrNull(3)?.toIntOrNull()
            val episode=parts.getOrNull(4)?.toIntOrNull()
            if(source=="maze"&&(season==null||episode==null||season !in 0..999||episode !in 1..9999))return@withPermit false
            val t=PublicCatalog.detail(source,key)?:return@withPermit false
            val id=t.tmdb?:throw ErrorLoadingException("Нет однозначного TMDB ID; видео не запрашивается")
            return@withPermit playback(Title(if(source=="maze")"tv" else "movie",id,t.name,t.name,t.year?:0,"",t.imdb.orEmpty()),season,episode,callback)
        }
        val json=if(data.length<=4096&&data.trimStart().startsWith("{"))runCatching{JSONObject(data)}.getOrNull() else null
        val p=data.split(':')
        val season=if(json!=null)json.optInt("season",-1).takeIf{it>=0} else p.getOrNull(2)?.toIntOrNull()
        val episode=if(json!=null)json.optInt("episode",-1).takeIf{it>0} else p.getOrNull(3)?.toIntOrNull()
        val kind=if(json!=null){if(season!=null||episode!=null)"tv" else "movie"}else p.firstOrNull().orEmpty()
        val id=(if(json!=null)json.optInt("tmdbID",0)else p.getOrNull(1)?.toIntOrNull())?.takeIf{it>0}?:return@withPermit false
        if(kind !in listOf("movie","tv")||kind=="tv"&&(season==null||episode==null||season !in 0..999||episode !in 1..9999)||json==null&&p.size!=(if(kind=="tv")4 else 2))return@withPermit false
        // Metadata must not prevent an exact-ID lookup of already authorized media.
        val local=fromCatalog(kind,id,season,episode,callback)
        val c=cfg()
        if(c==null){
            if(local)return@withPermit true
            throw ErrorLoadingException("Нет подключённого авторизованного источника для этого фильма.")
        }
        val t=fallback({metadataChoice({title(details(kind,id),kind,id)},{
            val n=json?.s("movieName")?.take(300)?:hostMetadata.load("https://www.themoviedb.org/$kind/$id")?.name?:error("TMDB title missing")
            Title(kind,id,n,n,0,"",if(kind=="movie")json?.s("imdbID").orEmpty() else "")
        })},{
            val alternative=try{PublicCatalog.byTmdb(kind,id)}catch(x:CancellationException){throw x}catch(_:Exception){null}
            val n=alternative?.name?:json?.s("movieName")?.take(300).orEmpty()
            Title(kind,id,n,n,alternative?.year?:0,"",alternative?.imdb.orEmpty())
        })
        try{emitLinks(c,t,season,episode,callback)||local}
        catch(x:CancellationException){throw x}catch(x:Exception){if(local)true else throw x}
    }
    private suspend fun emitLinks(c:VodConfig,t:Title,season:Int?,episode:Int?,callback:(ExtractorLink)->Unit):Boolean {
        val sources=try { sources(c,t) }
        catch(x:CancellationException){throw x}
        catch(x:AccessRequired){store.noteAccess(c.root,x.actionUrl);throw ErrorLoadingException(x.message.orEmpty())}
        catch(x:HttpStatus){throw ErrorLoadingException(VodRules.httpMessage(x.status))}
        catch(x:UnsupportedVodResponse){throw ErrorLoadingException(x.message.orEmpty())}
        catch(_:Exception){throw ErrorLoadingException("Не удалось получить каталог видеопровайдеров")}
        val found=mutableSetOf<String>()
        var accessDenied=false
        // Cap concurrent work, preserve source priority, stop after enough usable results.
        for(batch in sources.chunked(2)) {
            val results=coroutineScope{batch.map{s->async{
                try{Triple(s,withTimeoutOrNull(25_000){resolve(c,t,s,season,episode)}?:emptyList(),false)}
                catch(x:CancellationException){throw x}
                catch(x:AccessRequired){store.noteAccess(c.root,x.actionUrl);Triple(s,emptyList<Video>(),true)}
            }}.awaitAll()}
            accessDenied=accessDenied||results.any{it.third}
            for((source,vs,_) in results)for(video in vs){
                if(found.add(video.url))callback(newExtractorLink(name,source.name+" • "+video.voice,video.url){quality=video.quality})
            }
            if(found.size>=12)break
        }
        if(found.isEmpty()&&accessDenied)throw ErrorLoadingException("Видеосервер требует авторизацию. Открой настройки Capsule Online и проверь запрос доступа.")
        if(found.isEmpty())throw ErrorLoadingException("Авторизованный сервер не предоставил поддерживаемый поток. Проверь доступ, разрешённые домены видео и формат ответа.")
        return true
    }
}
