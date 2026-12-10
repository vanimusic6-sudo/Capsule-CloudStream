package com.capsule.online

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.widget.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.HttpURLConnection
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@CloudstreamPlugin
class CapsulePlugin : Plugin() {
    override fun load(context: Context) {
        val store = Store(context.applicationContext)
        registerMainAPI(CapsuleProvider(store))
        registerMainAPI(PlaylistProvider(store))
        openSettings = { uiContext ->
            var current=uiContext
            for(i in 0 until 12) {
                val a=current as? Activity
                if(a!=null) { a.runOnUiThread { store.settings(a) }; break }
                val next=(current as? android.content.ContextWrapper)?.baseContext ?: break
                if(next===current) break
                current=next
            }
        }
    }
}

internal class Vault(context: Context) {
    private val prefs = context.getSharedPreferences("capsule_cs_v2_secrets", Context.MODE_PRIVATE)
    private val alias = "capsule.cs.v2.aes"
    @Synchronized private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun encrypt(name: String, value: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD(name.toByteArray(Charsets.UTF_8))
        val bytes = c.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + bytes, Base64.NO_WRAP)
    }
    fun save(values: Map<String,String?>) {
        val e = prefs.edit()
        for ((name,value) in values) if (value == null) e.remove(name) else e.putString(name, encrypt(name,value))
        check(e.commit()) { "Secret storage write failed" }
    }
    fun read(name: String): String {
        val raw = prefs.getString(name,null) ?: return ""
        val b = Base64.decode(raw,Base64.NO_WRAP)
        require(b.size in 29..16384)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,b.copyOfRange(0,12)))
        c.updateAAD(name.toByteArray(Charsets.UTF_8))
        return String(c.doFinal(b.copyOfRange(12,b.size)),Charsets.UTF_8)
    }
}
internal suspend fun fetch(url: String, token: String, max: Int, accept: String = "application/json"): String = withContext(Dispatchers.IO) {
    require(Rules.host(url) != null && Rules.token(token))
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.instanceFollowRedirects=false
        c.connectTimeout=8000
        c.readTimeout=10000
        c.setRequestProperty("Accept",accept)
        if(token.isNotEmpty()) c.setRequestProperty("Authorization","Bearer " + token)
        check(c.responseCode in 200..299) { "HTTP " + c.responseCode }
        check(c.contentLength <= max)
        c.inputStream.use { stream ->
            val out=java.io.ByteArrayOutputStream()
            val buffer=ByteArray(8192)
            while(true) {
                ensureActive()
                val n=stream.read(buffer)
                if(n<0) break
                check(out.size()+n<=max) { "Response too large" }
                out.write(buffer,0,n)
            }
            out.toString("UTF-8")
        }
    } finally { c.disconnect() }
}
private fun JSONObject.str(k: String) = optString(k,"").takeIf { it.isNotBlank() && it!="null" }
private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal class Store(context: Context) {
    private val prefs=context.getSharedPreferences("capsule_cs_v2", Context.MODE_PRIVATE)
    private val vault=Vault(context)
    private val lock=Mutex()
    @Volatile private var cache: Triple<Long,Long,List<Item>>?=null
    @Volatile private var generation=0L
    private fun feedKey(endpoint:String)="feed:"+Rules.digest(endpoint)
    private fun endpoints()=listOf(prefs.getString("feed","").orEmpty(),prefs.getString("feed2","").orEmpty(),prefs.getString("feed3","").orEmpty())
    private val demo="""[{"id":"bbb","title":"Big Buck Bunny","year":2008,"plot":"© 2008 Blender Foundation / www.bigbuckbunny.org — CC BY 3.0","videos":[{"url":"https://download.blender.org/demo/movies/BBB/bbb_sunflower_1080p_30fps_normal.mp4","quality":1080,"voice":"Без слов"}]}]"""
    fun token()=vault.read("tmdb")
    fun configGeneration()=generation
    fun playlistConfigured()=prefs.getBoolean("playlistConfigured",false)
    suspend fun playlist():List<Channel> {
        val url=vault.read("iptvPlaylist")
        if(url.isBlank()||!playlistConfigured()) return emptyList()
        return PlaylistRules.parse(fetch(url,"",2_000_000,"application/x-mpegURL, text/plain, */*"),hosts()+setOfNotNull(Rules.host(url)))
    }
    fun hosts()=(prefs.getString("hosts","").orEmpty().split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }+setOf("download.blender.org")).toSet()
    private fun JSONObject.videos(h: Set<String>)=(optJSONArray("videos")?:JSONArray()).objects().take(30).mapNotNull { v ->
        val u=v.str("url")?.takeIf { Rules.allowed(it,h) } ?: return@mapNotNull null
        Video(u,v.optInt("quality",0).coerceIn(0,4320),v.str("voice")?.take(80)?:"Оригинал")
    }.let(Rules::sorted)
    private fun parse(raw: String,h:Set<String>):List<Item> {
        require(raw.length<=1_000_000)
        val arr=JSONArray(raw)
        require(arr.length()<=500)
        val result=arr.objects().mapNotNull { o ->
            val id=o.str("id")?.takeIf(Rules::id)?:return@mapNotNull null
            val title=o.str("title")?.take(300)?:return@mapNotNull null
            val eps=(o.optJSONArray("episodes")?:JSONArray()).objects().take(1000).mapNotNull { e ->
                val s=e.optInt("season",-1);val n=e.optInt("episode",-1);val vs=e.videos(h)
                if(s !in 0..999 || n !in 1..9999 || vs.isEmpty()) null else Ep(s,n,e.str("title")?.take(200)?:"Серия "+n,vs)
            }.groupBy { it.season to it.number }.values.map { group->group.first().copy(videos=Rules.sorted(group.flatMap { it.videos })) }.sortedWith(compareBy<Ep>{it.season}.thenBy{it.number})
            val vs=o.videos(h)
            if(vs.isEmpty() && eps.isEmpty()) return@mapNotNull null
            val cub=o.optJSONObject("cub")
            Item(id,o.optInt("tmdbId",0).takeIf {it>0},title,o.optInt("year",0).takeIf {it in 1880..2100},
                (o.str("plot")?:cub?.str("plot"))?.take(10000),(o.str("poster")?:cub?.str("poster"))?.takeIf { Rules.allowed(it,h+"image.tmdb.org") },vs,eps)
        }
        require(result.map {it.id}.distinct().size==result.size)
        return result
    }
    suspend fun entries(force:Boolean=false):List<Item> = lock.withLock {
        val now=android.os.SystemClock.elapsedRealtime()
        val gen=generation
        cache?.let { if(!force && it.first==gen && now-it.second<90_000) return@withLock it.third }
        val endpoints=endpoints().filter { it.isNotBlank() }.distinct()
        val h=hosts()
        val result=if(endpoints.isEmpty()) parse(prefs.getString("catalog",demo)?:demo,h)
        else {
            val responses=coroutineScope {
                endpoints.map { endpoint -> async {
                    try {
                        endpoint to parse(fetch(endpoint,vault.read(feedKey(endpoint)),1_000_000),h)
                    } catch (x:CancellationException) { throw x }
                    catch (_:Exception) { null }
                } }.awaitAll()
            }
            val successful=responses.filterNotNull()
            check(successful.isNotEmpty()) { "Все каталоги недоступны. Проверь подключение и авторизацию." }
            // Keep namespace stable when a higher-priority source fails.
            Rules.mergeCatalogs(endpoints.map { endpoint -> successful.firstOrNull { it.first==endpoint } ?: (endpoint to emptyList()) })
        }
        check(gen==generation) { "Catalog settings changed; retry" }
        cache=Triple(gen,android.os.SystemClock.elapsedRealtime(),result)
        result
    }
    private fun rawCatalogSize(size:Int)=size<=1_000_000
    fun settings(a:Activity) {
        val panel=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL;setPadding(24,16,24,16) }
        fun field(label:String,value:String="",secret:Boolean=false):EditText {
            panel.addView(TextView(a).apply{text=label})
            return EditText(a).apply { setText(value);inputType=if(secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE;maxLines=if(secret)1 else 8;panel.addView(this) }
        }
        val tm=field("TMDB Read Access Token (пусто — оставить прежний)",secret=true)
        val host=field("Разрешённые домены видео, через запятую",prefs.getString("hosts","").orEmpty())
        val feed=field("HTTPS URL разрешённого JSON-каталога",prefs.getString("feed","").orEmpty())
        val ft=field("Bearer-токен каталога (пусто — оставить прежний)",secret=true)
        val feed2=field("HTTPS URL второго каталога",prefs.getString("feed2","").orEmpty())
        val ft2=field("Bearer-токен второго каталога",secret=true)
        val feed3=field("HTTPS URL третьего каталога",prefs.getString("feed3","").orEmpty())
        val ft3=field("Bearer-токен третьего каталога",secret=true)
        val clear=CheckBox(a).apply{text="Удалить сохранённые токены";panel.addView(this)}
        val playlist=field("Персональная HTTPS M3U-ссылка IPTV (пусто — оставить прежнюю)",secret=true)
        val removePlaylist=CheckBox(a).apply { text="Удалить IPTV-плейлист";panel.addView(this) }
        panel.addView(TextView(a).apply { text=if(playlistConfigured()) "IPTV: ссылка сохранена" else "IPTV: не подключён. Получи персональную ссылку в личном кабинете поставщика." })
        val local=field("Локальная медиатека JSON (если URL не задан)",prefs.getString("catalog",demo).orEmpty())
        panel.addView(Button(a).apply {
            text="Открыть официальный личный кабинет Skaz"
            setOnClickListener { try { a.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://skaz.tv/lk/"))) } catch (_:Exception) {} }
        })
        panel.addView(TextView(a).apply{text="Skaz: привязка к этому расширению не поддерживается. This product uses the TMDB API but is not endorsed or certified by TMDB. themoviedb.org"})
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        panel.addView(Button(a).apply {
            text="Проверить подключение к каталогам"
            setOnClickListener {
                val inputs=listOf(feed to ft,feed2 to ft2,feed3 to ft3).map { (u,t) -> u.text.toString().trim() to t.text.toString().trim() }.filter { it.first.isNotBlank() }
                if(inputs.isEmpty() || inputs.any { !Rules.endpoint(it.first)||!Rules.token(it.second) }) {
                    Toast.makeText(a,"Проверь HTTPS URL и токены",Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val allowed=host.text.toString().split(',').map{it.trim().lowercase(Locale.ROOT)}.filter{it.isNotEmpty()}.toSet()+"download.blender.org"
                val clearStored=clear.isChecked
                isEnabled=false
                scope.launch {
                    try {
                        val report=withContext(Dispatchers.IO) {
                            inputs.mapIndexed { index,(u,t) -> async {
                                try {
                                    val token=if(clearStored) "" else t.ifEmpty { vault.read(feedKey(u)) }
                                    val entries=parse(fetch(u,token,1_000_000),allowed)
                                    "${index+1}: подключён, доступно ${entries.size}"
                                } catch (x:CancellationException) { throw x }
                                catch (_:Exception) { "${index+1}: ошибка сети, токена или формата" }
                            } }.awaitAll().joinToString("\n")
                        }
                        AlertDialog.Builder(a).setTitle("Проверка подключения").setMessage(report).setPositiveButton("OK",null).show()
                    } finally { isEnabled=true }
                }
            }
        })
        panel.addView(Button(a).apply {
            text="Проверить IPTV-плейлист"
            setOnClickListener {
                val input=playlist.text.toString().trim()
                val allowed=host.text.toString().split(',').map{it.trim().lowercase(Locale.ROOT)}.filter{it.isNotEmpty()}.toSet()
                isEnabled=false
                scope.launch {
                    try {
                        val report=withContext(Dispatchers.IO) {
                            try {
                                val u=input.ifEmpty { vault.read("iptvPlaylist") }
                                val domain=Rules.host(u) ?: error("Invalid playlist")
                                require(u.length<=4096)
                                val channels=PlaylistRules.parse(fetch(u,"",2_000_000,"application/x-mpegURL, text/plain, */*"),allowed+domain)
                                "Доступно каналов: ${channels.size}. Если список пуст, проверь разрешённые домены видео."
                            } catch (x:CancellationException) { throw x }
                            catch (_:Exception) { "Не удалось получить плейлист. Проверь ссылку и подписку." }
                        }
                        AlertDialog.Builder(a).setTitle("IPTV").setMessage(report).setPositiveButton("OK",null).show()
                    } finally { isEnabled=true }
                }
            }
        })
        val dialog=AlertDialog.Builder(a).setTitle("Capsule Online • Beta").setView(ScrollView(a).apply{addView(panel)}).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val t=tm.text.toString().trim()
                    val endpointInputs=listOf(feed to ft,feed2 to ft2,feed3 to ft3).map { (u,s) -> u.text.toString().trim() to s.text.toString().trim() }
                    require(Rules.token(t)&&endpointInputs.all { (u,s) -> Rules.token(s) && (u.isEmpty() && s.isEmpty() || Rules.endpoint(u)) })
                    val active=endpointInputs.map { it.first }.filter { it.isNotEmpty() }
                    require(active.distinct().size==active.size)
                    val h=host.text.toString().split(',').map{it.trim().lowercase(Locale.ROOT)}.filter{it.isNotEmpty()}.toSet()
                    require(h.size<=50 && h.all{Rules.host("https://"+it+"/")==it})
                    val raw=local.text.toString()
                    require(rawCatalogSize(raw.length))
                    if(active.isEmpty()) require(parse(raw,h+setOf("download.blender.org")).isNotEmpty())
                    val old=endpoints().filter { it.isNotEmpty() }
                    val updates=mutableMapOf<String,String?>()
                    old.filter { it !in active || clear.isChecked }.forEach { updates[feedKey(it)]=null }
                    if(clear.isChecked) {
                        updates["tmdb"]=null
                        active.forEach { updates[feedKey(it)]=null }
                    } else {
                        if(t.isNotEmpty()) updates["tmdb"]=t
                        endpointInputs.filter { it.second.isNotEmpty() }.forEach { (u,s) -> updates[feedKey(u)]=s }
                    }
                    val playlistInput=playlist.text.toString().trim()
                    require(playlistInput.isEmpty() || (playlistInput.length<=4096 && Rules.host(playlistInput)!=null))
                    val hasPlaylist=when {
                        clear.isChecked || removePlaylist.isChecked -> { updates["iptvPlaylist"]=null;false }
                        playlistInput.isNotEmpty() -> { updates["iptvPlaylist"]=playlistInput;true }
                        else -> playlistConfigured()
                    }
                    vault.save(updates)
                    prefs.edit().putBoolean("playlistConfigured",hasPlaylist).putString("hosts",h.joinToString(",")).putString("feed",endpointInputs[0].first)
                        .putString("feed2",endpointInputs[1].first).putString("feed3",endpointInputs[2].first).putString("catalog",raw).apply()
                    generation++
                    cache=null
                    dialog.dismiss()
                } catch (_:Exception) { local.error="Проверь URL, домены, JSON и хранилище токенов" }
            }
        };dialog.show()
    }
}
internal class CapsuleProvider(private val store:Store):MainAPI() {
    override var mainUrl="https://capsule.invalid"
    override var name="Capsule Online"
    override var lang="ru"
    override val supportedTypes=setOf(TvType.Movie,TvType.TvSeries)
    override val hasMainPage=true
    override val mainPage=mainPageOf("movies" to "Фильмы","series" to "Сериалы")
    private val slots=Semaphore(4)
    private val metaCache=ConcurrentHashMap<String,Pair<Long,JSONObject>>()
    private fun url(i:Item)=mainUrl+"/"+i.id
    private fun type(i:Item)=if(i.series) "tv" else "movie"
    private suspend fun meta(i:Item):JSONObject? {
        val id=i.tmdb?:return null
        val token=try {store.token()} catch (_:Exception){return null}
        if(token.isBlank())return null
        val k=type(i)+"/"+id
        val cacheKey=store.configGeneration().toString()+":"+k
        val now=android.os.SystemClock.elapsedRealtime()
        metaCache[cacheKey]?.let{if(now-it.first<600_000)return it.second}
        return slots.withPermit {
            try {
                val m=JSONObject(fetch("https://api.themoviedb.org/3/"+k+"?language=ru-RU",token,256_000))
                if(m.optInt("id")!=id)null else {
                    if(metaCache.size>=300)metaCache.clear()
                    metaCache[cacheKey]=now to m;m
                }
            }catch(x:CancellationException){throw x}catch(_:Exception){null}
        }
    }
    private fun year(i:Item,m:JSONObject?)=(m?.str("release_date")?:m?.str("first_air_date"))?.take(4)?.toIntOrNull()?:i.year
    private suspend fun card(i:Item):SearchResponse {
        val m=meta(i)
        val t=m?.str(if(i.series)"name" else "title")?:i.title
        val poster=Rules.image(m?.str("poster_path"),"w500")?:i.poster
        return if(i.series)newTvSeriesSearchResponse(t,url(i)){posterUrl=poster;year=year(i,m)}
            else newMovieSearchResponse(t,url(i)){posterUrl=poster;year=year(i,m)}
    }
    private suspend fun cards(items:List<Item>)=coroutineScope{items.map{async{card(it)}}.awaitAll()}
    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse {
        val items=store.entries().filter{it.series==(request.data=="series")}
        val p=page.coerceIn(1,1000)
        return newHomePageResponse(request,cards(items.drop((p-1)*20).take(20)),items.size>p*20)
    }
    override suspend fun search(query:String):List<SearchResponse> {
        val q=Rules.norm(query).take(300)
        if(q.isBlank())return emptyList()
        val items=store.entries()
        val matches=items.filter { Rules.norm(it.title).contains(q) }
        if(matches.size>=40) return cards(matches.take(40))
        val token=try { store.token() } catch (_:Exception) { "" }
        if(token.isBlank()) return cards(matches)
        val encoded=java.net.URLEncoder.encode(query.trim().take(300),"UTF-8")
        val remote=coroutineScope {
            listOf("movie","tv").map { kind -> async {
                try {
                    val obj=JSONObject(fetch("https://api.themoviedb.org/3/search/"+kind+"?language=ru-RU&include_adult=false&query="+encoded,token,256_000))
                    (obj.optJSONArray("results")?:JSONArray()).objects().mapNotNull { hit ->
                        hit.optInt("id",0).takeIf { it>0 }?.let { kind to it }
                    }.toSet()
                } catch (x:CancellationException) { throw x } catch (_:Exception) { emptySet() }
            } }.awaitAll().flatten().toSet()
        }
        return cards((matches+items.filter { it.tmdb!=null && (type(it) to it.tmdb) in remote }).distinctBy { it.id }.take(40))
    }
    private fun applyMeta(r:LoadResponse,i:Item,m:JSONObject?) {
        r.posterUrl=Rules.image(m?.str("poster_path"),"w500")?:i.poster
        r.backgroundPosterUrl=Rules.image(m?.str("backdrop_path"),"w1280")
        r.year=year(i,m)
        r.plot=listOfNotNull(m?.str("overview")?:i.plot,if(m!=null)"Источник метаданных: TMDB" else null,if(i.id=="bbb")"© 2008 Blender Foundation / www.bigbuckbunny.org — CC BY 3.0" else null).distinct().joinToString("\n\n").takeIf{it.isNotBlank()}
        r.tags=m?.optJSONArray("genres")?.objects()?.mapNotNull{it.str("name")}
        r.duration=m?.optInt("runtime",0)?.takeIf{it>0}
    }
    override suspend fun load(url:String):LoadResponse? {
        val i=store.entries().firstOrNull{this.url(it)==url}?:return null
        val m=meta(i)
        val t=m?.str(if(i.series)"name" else "title")?:i.title
        return if(i.series)newTvSeriesLoadResponse(t,url,TvType.TvSeries,i.episodes.map{ ep ->
            newEpisode(i.id+":"+ep.season+":"+ep.number,initializer={season=ep.season;episode=ep.number;name=ep.title},fix=false)
        }){applyMeta(this,i,m)}
        else newMovieLoadResponse(t,url,TvType.Movie,i.id){applyMeta(this,i,m)}
    }
    override suspend fun loadLinks(data:String,isCasting:Boolean,subtitleCallback:(SubtitleFile)->Unit,callback:(ExtractorLink)->Unit):Boolean {
        val p=data.split(':')
        if(p.size !in listOf(1,3)||!Rules.id(p[0]))return false
        val i=store.entries(force=true).firstOrNull{it.id==p[0]}?:return false
        val v=if(p.size==1&&!i.series)i.videos else if(p.size==3&&i.series)i.episodes.firstOrNull{it.season==p[1].toIntOrNull()&&it.number==p[2].toIntOrNull()}?.videos.orEmpty() else emptyList()
        val valid=Rules.sorted(v).filter{Rules.allowed(it.url,store.hosts())}
        for(x in valid)callback(newExtractorLink(name,x.voice+" • "+(if(x.quality>0)x.quality.toString()+"p" else "Auto"),x.url){quality=x.quality})
        return valid.isNotEmpty()
    }
}
