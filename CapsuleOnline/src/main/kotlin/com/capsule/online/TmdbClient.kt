package com.capsule.online

import org.json.JSONObject
import kotlinx.coroutines.CancellationException

internal suspend fun tmdbFetch(path:String,params:Map<String,String>,key:String):JSONObject {
    val request=TmdbRules.request(path,params,key)
    try {
        val result=JSONObject(fetch(request.url,request.bearer,512_000))
        check(!result.has("success")||result.optBoolean("success")){"TMDB отклонил запрос"}
        return result
    } catch(x:CancellationException) { throw x }
    catch(x:HttpStatus) { throw IllegalStateException("TMDB: "+VodRules.httpMessage(x.status)) }
    catch(_:Exception) { throw IllegalStateException("TMDB: ошибка сети или формата ответа") }
}
