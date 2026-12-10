package com.capsule.online

import org.json.JSONObject

internal class AccessRequired(val actionUrl:String?):IllegalStateException("Сервер требует вход или активную подписку. Открой настройки Capsule Online для проверки доступа.")
internal class UnsupportedVodResponse:IllegalStateException("Сервер требует неподдерживаемый клиентский мост. Воспроизведение не начато.")

internal object AccessResponse {
    private val linkFields=listOf("url","link","pay","pay_url","payurl","buy","account")
    fun denial(o:JSONObject,root:String):AccessRequired? {
        if(!VodRules.denied(o.optBoolean("accsdb"),o.optBoolean("blocked"),o.opt("error"),o.optInt("code",0)))return null
        val link=linkFields.asSequence().mapNotNull{
            val raw=o.opt(it) as? String
            raw?.let { url->VodRules.accountAction(root,url) }
        }.firstOrNull()
        // Never render server HTML, execute a script or send a pairing URL to a QR service.
        return AccessRequired(link)
    }
    fun check(o:JSONObject,root:String){
        denial(o,root)?.let{throw it}
        if(o.optBoolean("rch",false))throw UnsupportedVodResponse()
    }
}
