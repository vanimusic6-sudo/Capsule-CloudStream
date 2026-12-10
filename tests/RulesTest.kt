package com.capsule.online
fun main() {
    val h=setOf("media.example.org")
    check(Rules.allowed("https://media.example.org/a.mp4",h))
    for(x in listOf("http://media.example.org/a","https://media.example.org.evil.org/a","https://media.example.org@evil.org/a","https://127.0.0.1/a","https://media.example.org:80/a","https://media.example.org/a#x"))check(!Rules.allowed(x,h))
    check(Rules.image("/../a.jpg","w500")==null)
    check(Rules.image("/ab.jpg","w500")=="https://image.tmdb.org/t/p/w500/ab.jpg")
    check(!Rules.token("abc\nxyz"))
    check(!Rules.id("../a"))
    val a=Video("https://media.example.org/a",1080,"Дубляж")
    val b=Video("https://media.example.org/b",2160,"LostFilm")
    check(Rules.sorted(listOf(b,a,a))==listOf(a,b))
    check(Rules.norm("ЁЛКА")=="елка")
    println("Rules checks passed")
}
