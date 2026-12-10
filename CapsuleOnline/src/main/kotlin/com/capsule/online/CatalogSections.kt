package com.capsule.online
internal data class Section(val key:String,val label:String,val kind:String,val genre:String?=null,val wikiGenre:String?=null,val tmdbGenre:Int?=null,val ranked:Boolean=false)
internal object CatalogSections {
    val all=listOf(
        Section("movie","Фильмы","movie"),
        Section("tv","Сериалы","tv"),
        Section("movie_top","Высокие оценки • кино","movie",ranked=true),
        Section("tv_top","Высокие оценки • сериалы","tv",ranked=true),
        Section("movie_action","Боевики и приключения","movie","Action","Q188473",28),
        Section("movie_comedy","Комедии","movie","Comedy","Q157443",35),
        Section("movie_scifi","Научная фантастика","movie","Science-Fiction","Q471839",878),
        Section("movie_animation","Анимационные фильмы","movie","Animation","Q202866",16),
        Section("movie_thriller","Триллеры","movie","Thriller","Q2484376",53),
        Section("movie_documentary","Документальное кино","movie","Documentary","Q93204",99),
        Section("tv_drama","Драмы","tv","Drama",tmdbGenre=18),
        Section("tv_comedy","Комедийные сериалы","tv","Comedy",tmdbGenre=35),
        Section("tv_crime","Криминальные сериалы","tv","Crime",tmdbGenre=80),
        Section("tv_scifi","Фантастические сериалы","tv","Science-Fiction",tmdbGenre=10765),
        Section("tv_action","Приключенческие сериалы","tv","Action",tmdbGenre=10759),
        Section("tv_mystery","Детективы и тайны","tv","Mystery",tmdbGenre=9648),
        Section("open","Свободные фильмы • без аккаунта","open"),
        Section("library","Подключённая медиатека","library")
    )
    fun get(key:String)=all.firstOrNull{it.key==key}
    fun movieQuery(s:Section):String {
        require(s.kind=="movie")
        return "haswbstatement:P31=Q11424"+(s.wikiGenre?.let{" haswbstatement:P136="+it}?:"")
    }
    fun pageOffset(page:Int,size:Int)=(page.coerceIn(1,500)-1)*size
}
