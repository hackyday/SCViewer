package com.scviewer.fire.network

import android.webkit.CookieManager
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Cookie della WebView su ogni richiesta HTTP nativa, redirect inclusi.
 *
 * Gli endpoint del sito rimandano al dominio canonico (es.
 * streamingcommunityz.charity → streamingcommunityz.services): un header
 * "Cookie" impostato una volta sulla richiesta iniziale resterebbe quello
 * dell'host di partenza, perdendo la sessione (Premium compreso) salvata
 * sull'host di destinazione. Come network interceptor viene eseguito di nuovo
 * per ogni hop e legge i cookie dell'URL corrente dalla CookieManager.
 */
object WebViewCookieInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(request.url.toString())
        }.getOrNull()
        val next = if (cookie.isNullOrBlank()) request
        else request.newBuilder().header("Cookie", cookie).build()
        return chain.proceed(next)
    }
}
