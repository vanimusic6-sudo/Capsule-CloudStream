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
        registerMainAPI(LampacProvider(store))
        registerMainAPI(CapsuleProvider(store))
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
internal class HttpStatus(val status:Int):java.io.IOException("HTTP "+status)
internal suspend fun fetch(url: String, token: String, max: Int): String = withContext(Dispatchers.IO) {
    require(Rules.host(url) != null && Rules.token(token))
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.instanceFollowRedirects=false
        c.connectTimeout=8000
        c.readTimeout=10000
        c.setRequestProperty("Accept","application/json")
        c.setRequestProperty("User-Agent","CapsuleOnline/0.9 (https://github.com/vanimusic6-sudo/Capsule-CloudStream)")
        if(token.isNotEmpty()) c.setRequestProperty("Authorization","Bearer " + token)
        val status=c.responseCode
        if(status !in 200..299) throw HttpStatus(status)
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
    } catch(x:HttpStatus) { throw x }
    catch(x:CancellationException) { throw x }
    catch(_:java.io.IOException) { throw java.io.IOException("Сетевая ошибка HTTPS") }
    finally { c.disconnect() }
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
    fun settingsGeneration()=generation
    fun hasConfiguredCatalogs()=endpoints().any{it.isNotBlank()}
    suspend fun authorizedVideos(kind:String,id:Int,season:Int?,episode:Int?):List<Video> {
        if(!hasConfiguredCatalogs())return emptyList()
        val allowed=hosts()
        return Rules.catalogVideos(entries(force=true),kind,id,season,episode).filter{Rules.allowed(it.url,allowed)}
    }
    private data class PendingAccess(val root:String,val url:String?,val time:Long)
    @Volatile private var pendingAccess:PendingAccess?=null
    fun noteAccess(root:String,url:String?) {
        if(prefs.getString("vodRoot","").orEmpty()==root)
            pendingAccess=PendingAccess(root,url?.let{VodRules.accountAction(root,it)},android.os.SystemClock.elapsedRealtime())
    }
    private fun accessLink(root:String):String? {
        val p=pendingAccess?:return null
        if(p.root!=root||android.os.SystemClock.elapsedRealtime()-p.time>300_000)return null
        return p.url
    }
    fun vodConfig():VodConfig? {
        val root=prefs.getString("vodRoot","").orEmpty()
        return if(root.isBlank()) null else VodConfig(root,vault.read("vod:"+Rules.digest(root)),hosts()+setOfNotNull(Rules.host(root)))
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
        val tm=field("TMDB API Key (v3) или Read Access Token (v4)",secret=true)
        panel.addView(TextView(a).apply{text=if(runCatching{token().isNotBlank()}.getOrDefault(false))"TMDB: ключ сохранён (пустое поле оставит его без изменений)" else "TMDB: ключ необязателен. Если штатный каталог недоступен, используются Wikidata и TVmaze. Открытые фильмы работают отдельно."})
        panel.addView(Button(a).apply{
            text="Получить ключ TMDB"
            setOnClickListener{try{a.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://www.themoviedb.org/settings/api")))}catch(_:Exception){Toast.makeText(a,"Открой themoviedb.org/settings/api",Toast.LENGTH_LONG).show()}}
        })
        val host=field("Разрешённые домены видео, через запятую",prefs.getString("hosts","").orEmpty())
        val feed=field("HTTPS URL разрешённого JSON-каталога",prefs.getString("feed","").orEmpty())
        val ft=field("Bearer-токен каталога (пусто — оставить прежний)",secret=true)
        val feed2=field("HTTPS URL второго каталога",prefs.getString("feed2","").orEmpty())
        val ft2=field("Bearer-токен второго каталога",secret=true)
        val feed3=field("HTTPS URL третьего каталога",prefs.getString("feed3","").orEmpty())
        val ft3=field("Bearer-токен третьего каталога",secret=true)
        val vodRoot=field("HTTPS адрес своего сервера Lampac VOD (без пути)",prefs.getString("vodRoot","").orEmpty())
        val vodToken=field("Пользовательский токен Lampac (не root-пароль)",secret=true)
        panel.addView(TextView(a).apply{text="Capsule VOD использует документированный API вашего сервера Lampac и TMDB. Используйте только источники, к которым у вас есть законный доступ. Skaz VOD не проверен."})
        val clear=CheckBox(a).apply{text="Удалить сохранённые токены";panel.addView(this)}
        val local=field("Локальная медиатека JSON (если URL не задан)",prefs.getString("catalog",demo).orEmpty())
        panel.addView(Button(a).apply {
            text="Открыть официальный личный кабинет Skaz"
            setOnClickListener { try { a.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://skaz.tv/lk/"))) } catch (_:Exception) {} }
        })
        panel.addView(TextView(a).apply{text="Вход Skaz в браузере не привязывает CloudStream. Используй официальный личный кабинет; API стороннего VOD-клиента не подтверждён. This product uses the TMDB API but is not endorsed or certified by TMDB. themoviedb.org"})
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        panel.addView(Button(a).apply{
            text="Открыть запрос доступа от видеосервера"
            setOnClickListener{
                val root=vodRoot.text.toString().trim().trimEnd('/')
                val url=accessLink(root)
                if(url==null) {
                    Toast.makeText(a,"Нет подтверждённой ссылки. Сначала проверь доступ к своему VOD-серверу.",Toast.LENGTH_LONG).show()
                } else {
                    AlertDialog.Builder(a).setTitle("Вход на сайте сервиса")
                        .setMessage("Открыть "+Rules.host(url)+" в браузере? Вход выполняется на сайте, не в расширении. После завершения повтори проверку доступа.")
                        .setNegativeButton("Отмена",null).setPositiveButton("Открыть"){_,_->
                            try{a.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))}
                            catch(_:Exception){Toast.makeText(a,"Не удалось открыть браузер",Toast.LENGTH_LONG).show()}
                        }.show()
                }
            }
        })
        panel.addView(Button(a).apply{
            text="Проверить только TMDB"
            setOnClickListener{
                val input=TmdbRules.normalize(tm.text.toString())
                if(!TmdbRules.valid(input)){tm.error="Нужен API Key или Read Access Token";return@setOnClickListener}
                val clearing=clear.isChecked
                isEnabled=false
                scope.launch{
                    try{
                        val report=withContext(Dispatchers.IO){
                            try{
                                val key=if(clearing)"" else input.ifEmpty{token()}
                                if(key.isBlank()) {
                                    val host=object:com.lagradost.cloudstream3.metaproviders.TmdbProvider(){
                                        override val useMetaLoadResponse=true
                                    }
                                    val result=host.getMainPage(1,MainPageRequest("Популярное","movie",false))
                                    val count=result.items.sumOf{it.list.size}
                                    check(count>0)
                                    "Штатный TMDB CloudStream доступен: $count карточек"
                                } else {
                                    val obj=tmdbFetch("movie/popular",mapOf("page" to "1"),key)
                                    val count=obj.optJSONArray("results")?.length()?:error("Invalid catalog")
                                    "TMDB доступен. Фильмов на первой странице: $count"
                                }
                            }catch(x:CancellationException){throw x}
                            catch(x:Exception){x.message?.takeIf{it.startsWith("TMDB:")} ?: "Не удалось открыть каталог TMDB"}
                        }
                        if(!a.isFinishing&&!a.isDestroyed) AlertDialog.Builder(a).setTitle("TMDB").setMessage(report).setPositiveButton("OK",null).show()
                    }finally{isEnabled=true}
                }
            }
        })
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
            text="Проверить VOD и TMDB"
            setOnClickListener {
                val root=vodRoot.text.toString().trim().trimEnd('/')
                val inputToken=vodToken.text.toString().trim()
                val tmInput=TmdbRules.normalize(tm.text.toString())
                val clearing=clear.isChecked
                if(!VodRules.root(root)||!Rules.token(inputToken)||!TmdbRules.valid(tmInput)) {
                    Toast.makeText(a,"Проверь HTTPS адрес и токены",Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                isEnabled=false
                scope.launch {
                    try {
                        val result=withContext(Dispatchers.IO) {
                            suspend fun report(label:String,action:suspend ()->String):String {
                                return try { label+": "+action() }
                                catch(x:CancellationException){throw x}
                                catch(x:HttpStatus){label+": "+VodRules.httpMessage(x.status)}
                                catch(_:Exception){label+": недоступен или ответ не соответствует API"}
                            }
                            val meta=async { report("TMDB") {
                                val key=if(clearing) "" else tmInput.ifEmpty{vault.read("tmdb")}
                                if(key.isBlank()) "токен не задан" else {
                                    val response=tmdbFetch("configuration",emptyMap(),key)
                                    check(response.optJSONObject("images")!=null)
                                    "токен принят"
                                }
                            }}
                            val vod=async { report("Lampac") {
                                val key=if(clearing) "" else inputToken.ifEmpty{vault.read("vod:"+Rules.digest(root))}
                                val url=VodRules.query(root+"/lite/events",mapOf("id" to "550","tmdb_id" to "550","source" to "tmdb","serial" to "0","life" to "false","rjson" to "true")+(if(key.isBlank())emptyMap()else mapOf("token" to key)))
                                val raw=fetch(url,"",256_000)
                                val trimmed=raw.trimStart()
                                if(trimmed.startsWith("[")) {
                                    val count=JSONArray(trimmed).length()
                                    "API вернул $count записей источников. Это не подтверждает воспроизведение."
                                } else {
                                    val obj=JSONObject(trimmed)
                                    val denied=AccessResponse.denial(obj,root)
                                    if(denied!=null){
                                        noteAccess(root,denied.actionUrl)
                                        if(denied.actionUrl!=null)"сервер требует вход; доступна ссылка на сайт сервиса" else "сервер требует вход; проверенной ссылки нет"
                                    } else if(obj.optBoolean("rch",false))"сервер требует неподдерживаемый клиентский мост"
                                    else if(obj.optJSONArray("online")!=null)"API ответил; источников: "+obj.optJSONArray("online")!!.length()+". Воспроизведение не проверено."
                                    else "неподдерживаемый ответ API"
                                }
                            }}
                            meta.await()+"\n"+vod.await()
                        }
                        if(!a.isFinishing&&!a.isDestroyed) AlertDialog.Builder(a).setTitle("Проверка VOD").setMessage(result).setPositiveButton("OK",null).show()
                    } finally { isEnabled=true }
                }
            }
        })
        val dialog=AlertDialog.Builder(a).setTitle("Capsule Online • Beta").setView(ScrollView(a).apply{addView(panel)}).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val root=vodRoot.text.toString().trim().trimEnd('/')
                    val vt=vodToken.text.toString().trim()
                    require((root.isEmpty()&&vt.isEmpty()||VodRules.root(root))&&Rules.token(vt))
                    val t=TmdbRules.normalize(tm.text.toString())
                    val endpointInputs=listOf(feed to ft,feed2 to ft2,feed3 to ft3).map { (u,s) -> u.text.toString().trim() to s.text.toString().trim() }
                    require(TmdbRules.valid(t)&&endpointInputs.all { (u,s) -> Rules.token(s) && (u.isEmpty() && s.isEmpty() || Rules.endpoint(u)) })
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
                    val oldRoot=prefs.getString("vodRoot","").orEmpty()
                    if(oldRoot.isNotEmpty()&&(oldRoot!=root||clear.isChecked)) updates["vod:"+Rules.digest(oldRoot)]=null
                    if(root.isNotEmpty()) {
                        if(clear.isChecked) updates["vod:"+Rules.digest(root)]=null
                        else if(vt.isNotEmpty()) updates["vod:"+Rules.digest(root)]=vt
                    }
                    vault.save(updates)
                    prefs.edit().putString("vodRoot",root).putString("hosts",h.joinToString(",")).putString("feed",endpointInputs[0].first)
                        .putString("feed2",endpointInputs[1].first).putString("feed3",endpointInputs[2].first).putString("catalog",raw).apply()
                    generation++
                    pendingAccess=null
                    cache=null
                    dialog.dismiss()
                } catch (_:Exception) { local.error="Проверь URL, домены, JSON и хранилище токенов" }
            }
        };dialog.show()
    }
}
internal class CapsuleProvider(private val store:Store):MainAPI() {
    override var mainUrl="https://capsule.invalid"
    override var name="Capsule Library"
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
        val cacheKey=store.settingsGeneration().toString()+":"+k
        val now=android.os.SystemClock.elapsedRealtime()
        metaCache[cacheKey]?.let{if(now-it.first<600_000)return it.second}
        return slots.withPermit {
            try {
                val m=tmdbFetch(k,emptyMap(),token)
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
         val remote=coroutineScope {
            listOf("movie","tv").map { kind -> async {
                try {
                    val obj=tmdbFetch("search/"+kind,mapOf("include_adult" to "false","query" to query.trim().take(300)),token)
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
