package com.capsule.online

internal data class Channel(val id:String,val title:String,val group:String,val url:String)

internal object PlaylistRules {
    private val attr = Regex("""(?:^|\s)([A-Za-z0-9_-]+)="([^"]*)"""")
    fun parse(raw:String, hosts:Set<String>):List<Channel> {
        require(raw.length<=2_000_000)
        val lines=raw.removePrefix("\uFEFF").lineSequence().iterator()
        require(lines.hasNext() && lines.next().trim().startsWith("#EXTM3U"))
        val result=linkedMapOf<String,Channel>()
        var pending:Pair<String,Map<String,String>>?=null
        while(lines.hasNext() && result.size<5000) {
            val line=lines.next().trim()
            if(line.length>8192) { pending=null; continue }
            if(line.startsWith("#EXTINF:")) {
                // Locate the first comma outside quoted attributes.
                var quoted=false
                var delimiter=-1
                for(i in line.indices) {
                    if(line[i]=='"') quoted=!quoted
                    if(line[i]==','&&!quoted) { delimiter=i;break }
                }
                val title=if(delimiter>=0) line.substring(delimiter+1).trim().take(200) else ""
                pending=if(title.isBlank()||title.any{it.isISOControl()}) null
                    else title to attr.findAll(line.substring(0,delimiter)).associate { it.groupValues[1] to it.groupValues[2] }
            } else if(line.startsWith("#EXT-X-")) {
                // HLS media/variant playlists are streams, not channel lists.
                error("Expected channel playlist, not HLS media playlist")
            } else if(line.isNotBlank()&&!line.startsWith("#")) {
                val item=pending
                pending=null
                if(item!=null&&Rules.allowed(line,hosts)) {
                    val (title,attrs)=item
                    val group=attrs["group-title"].orEmpty().trim().take(100).filterNot { it.isISOControl() }.ifBlank{"Телеканалы"}
                    // Prefer stable playlist IDs. Do not put the credential-bearing URL into a public card.
                    val key=attrs["tvg-id"]?.trim()?.takeIf { it.isNotBlank() } ?: title
                    val id="tv_"+Rules.digest(key+"\u0000"+group+"\u0000"+title).take(48)
                    result.putIfAbsent(id,Channel(id,title,group,line))
                }
            }
        }
        return result.values.toList()
    }
}
