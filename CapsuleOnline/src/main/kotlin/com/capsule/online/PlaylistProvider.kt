package com.capsule.online

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PlaylistProvider(private val store:Store):MainAPI() {
    override var mainUrl="https://capsule.invalid/iptv"
    override var name="Capsule IPTV"
    override var lang="ru"
    override val supportedTypes=setOf(TvType.Live)
    override val hasMainPage=true
    override val mainPage=mainPageOf("channels" to "Телеканалы")
    private val mutex=Mutex()
    private var cache:Triple<Long,Long,List<Channel>>?=null
    private suspend fun channels():List<Channel> = mutex.withLock {
        val gen=store.configGeneration()
        val now=android.os.SystemClock.elapsedRealtime()
        cache?.let { if(it.first==gen&&now-it.second<60_000) return@withLock it.third }
        val items=store.playlist()
        check(gen==store.configGeneration()){"Playlist settings changed"}
        cache=Triple(gen,android.os.SystemClock.elapsedRealtime(),items)
        items
    }
    private fun card(c:Channel)=newLiveSearchResponse(c.title,mainUrl+"/"+c.id)
    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse {
        val channels=channels()
        val p=page.coerceIn(1,100)
        return newHomePageResponse(request,channels.drop((p-1)*50).take(50).map(::card),channels.size>p*50)
    }
    override suspend fun search(query:String):List<SearchResponse> {
        val q=Rules.norm(query).take(200)
        if(q.isBlank()) return emptyList()
        return channels().filter{Rules.norm(it.title+" "+it.group).contains(q)}.take(100).map(::card)
    }
    override suspend fun load(url:String):LoadResponse? {
        val c=channels().firstOrNull{mainUrl+"/"+it.id==url}?:return null
        return newLiveStreamLoadResponse(c.title,url,c.id){plot=c.group}
    }
    override suspend fun loadLinks(data:String,isCasting:Boolean,subtitleCallback:(SubtitleFile)->Unit,callback:(ExtractorLink)->Unit):Boolean {
        if(isCasting||!Rules.id(data)) return false
        val channel=channels().firstOrNull{it.id==data}?:return false
        callback(newExtractorLink(name,channel.title,channel.url))
        return true
    }
}
