package com.capsule.online

import java.net.URI
import java.util.Locale

internal data class Video(val url: String, val quality: Int, val voice: String, val source: Int = 0)
internal data class Ep(val season: Int, val number: Int, val title: String, val videos: List<Video>)
internal data class Item(val id: String, val tmdb: Int?, val title: String, val year: Int?, val plot: String?, val poster: String?, val videos: List<Video>, val episodes: List<Ep>) {
    val series get() = episodes.isNotEmpty()
}
internal object Rules {
    private val dns = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
    fun host(raw: String): String? {
        if (raw.length > 8192 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val u = try { URI(raw) } catch (_: Exception) { return null }
        val h = u.host?.lowercase(Locale.ROOT) ?: return null
        if (u.scheme != "https" || u.rawUserInfo != null || u.rawFragment != null || u.port !in listOf(-1,443)) return null
        if (h.length > 253 || !dns.matches(h) || h.substringAfterLast('.').all { it.isDigit() } || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".localhost")) return null
        return h
    }
    fun allowed(raw: String, hosts: Set<String>) = host(raw)?.let { it in hosts } == true
    fun id(raw: String) = raw.matches(Regex("[a-zA-Z0-9_-]{1,64}"))
    fun token(raw: String) = raw.length <= 4096 && raw.none { it.isWhitespace() || it.isISOControl() }
    fun norm(s: String) = s.trim().lowercase(Locale.ROOT).replace('ё','е')
    private val voices = listOf("rhs","дубляж","lostfilm","tvshow")
    private fun rank(v: Video) = voices.indexOfFirst { norm(v.voice).contains(it) }.let { if(it < 0) voices.size else it }
    fun sorted(v: List<Video>) = v.filter { !norm(it.voice).contains("18+") }.sortedWith(compareBy<Video> { rank(it) }.thenByDescending { it.quality }.thenBy { it.source }).distinctBy { it.url }
    fun endpoint(raw: String) = host(raw) != null && URI(raw).rawQuery == null
    fun digest(raw: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    fun mergeCatalogs(catalogs: List<Pair<String, List<Item>>>): List<Item> {
        val groups = linkedMapOf<String, MutableList<Item>>()
        catalogs.forEachIndexed { index, (endpoint, items) ->
            for (item in items) {
                val kind = if (item.series) "tv" else "movie"
                val key = item.tmdb?.let { "tmdb_${kind}_$it" }
                    ?: "src_" + digest(endpoint + "\u0000" + item.id).take(48)
                val tagged = item.copy(
                    videos = item.videos.map { it.copy(source = index) },
                    episodes = item.episodes.map { ep -> ep.copy(videos = ep.videos.map { it.copy(source = index) }) }
                )
                groups.getOrPut(key) { mutableListOf() }.add(tagged)
            }
        }
        return groups.map { (key, group) ->
            val first = group.first()
            first.copy(
                id = key,
                plot = group.firstNotNullOfOrNull { it.plot },
                poster = group.firstNotNullOfOrNull { it.poster },
                videos = sorted(group.flatMap { it.videos }),
                episodes = group.flatMap { it.episodes }.groupBy { it.season to it.number }.values
                    .map { eps -> eps.first().copy(videos = sorted(eps.flatMap { it.videos })) }
                    .sortedWith(compareBy<Ep> { it.season }.thenBy { it.number })
            )
        }
    }
    fun catalogVideos(items:List<Item>,kind:String,tmdb:Int,season:Int?,episode:Int?):List<Video> {
        if(tmdb<=0||kind !in setOf("movie","tv"))return emptyList()
        if(kind=="movie"&&(season!=null||episode!=null))return emptyList()
        if(kind=="tv"&&(season==null||episode==null||season !in 0..999||episode !in 1..9999))return emptyList()
        return sorted(items.filter{it.tmdb==tmdb&&it.series==(kind=="tv")}.flatMap{
            if(kind=="movie")it.videos else it.episodes.filter{e->e.season==season&&e.number==episode}.flatMap{e->e.videos}
        })
    }
    fun image(path: String?, size: String) = path?.takeIf { it.matches(Regex("/[A-Za-z0-9_-]+\\.(jpg|jpeg|png|webp)")) && size in setOf("w500","w1280") }?.let { "https://image.tmdb.org/t/p/" + size + it }
}
