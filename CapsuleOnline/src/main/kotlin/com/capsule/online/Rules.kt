package com.capsule.online

import java.net.URI
import java.util.Locale

internal data class Video(val url: String, val quality: Int, val voice: String)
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
    fun sorted(v: List<Video>) = v.filter { !norm(it.voice).contains("18+") }.sortedWith(compareBy<Video> { rank(it) }.thenByDescending { it.quality }).distinctBy { it.url }
    fun image(path: String?, size: String) = path?.takeIf { it.matches(Regex("/[A-Za-z0-9_-]+\\.(jpg|jpeg|png|webp)")) && size in setOf("w500","w1280") }?.let { "https://image.tmdb.org/t/p/" + size + it }
}
