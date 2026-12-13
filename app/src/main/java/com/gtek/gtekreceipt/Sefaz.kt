package com.gtek.gtekreceipt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

data class FetchResult(
    val requestUrl: String,
    val finalUrl: String,
    val code: Int,
    val message: String,
    val protocol: String,
    val contentType: String?,
    val charset: String,
    val bytes: Int,
    val ms: Long,
    val redirects: List<String>,
    val requestHeaders: String,
    val responseHeaders: String,
    val body: String,
) {
    val isXml: Boolean
        get() = contentType?.contains("xml", true) == true ||
            body.trimStart().startsWith("<?xml") ||
            body.contains("<nfeProc", true)

    /** Plain-language notes about what came back. */
    fun analysis(): List<String> {
        val notes = mutableListOf<String>()
        val lower = body.lowercase()
        if (code !in 200..299) notes += "HTTP $code: the server refused or failed. See the body for its message."
        if (isXml) notes += "This is XML." else notes += "This is an HTML page (not XML)."
        Regex("(?is)<title[^>]*>(.*?)</title>").find(body)?.let { notes += "Page title: ${Nfce.htmlToText(it.groupValues[1]).take(120)}" }
        val items = Regex("id=\"Item\\s*\\+\\s*\\d+\"", RegexOption.IGNORE_CASE).findAll(body).count()
        if (!isXml) notes += "Items in the standard RJ/SVRS layout (id=\"Item + n\"): $items"
        if (isXml) notes += "XML items (<det>): ${Regex("<det\\b", RegexOption.IGNORE_CASE).findAll(body).count()}"
        Regex("Valor a pagar[^0-9]{0,200}?([\\d.]+,\\d{2})", RegexOption.IGNORE_CASE).find(Nfce.htmlToText(body))
            ?.let { notes += "Valor a pagar: R$ ${it.groupValues[1]}" }
        if (listOf("captcha", "recaptcha", "hcaptcha", "g-recaptcha").any { it in lower })
            notes += "The page mentions a CAPTCHA. This state's site wants a person to solve it, so automatic reading won't work there."
        if (listOf("não encontrad", "nao encontrad", "inexistente", "não localizad", "nao localizad").any { it in lower })
            notes += "The page says the receipt was not found. It may be too new (wait a few minutes), a test receipt, or the wrong state."
        if (listOf("acesso negado", "access denied", "forbidden", "bloquead").any { it in lower })
            notes += "The page says access is denied/blocked. Some SEFAZ sites block requests from outside Brazil."
        if (body.length < 3000 && "<script" in lower && items == 0)
            notes += "Very short page with scripts: the data may be loaded by JavaScript after the page opens."
        if (redirects.isNotEmpty()) notes += "Followed ${redirects.size} redirect(s)."
        return notes
    }
}

object Sefaz {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    /** Keeps session cookies between redirects (several SEFAZ sites need that). */
    private val cookies = object : CookieJar {
        private val store = mutableMapOf<String, MutableList<Cookie>>()
        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val list = store.getOrPut(url.host) { mutableListOf() }
            for (c in cookies) { list.removeAll { it.name == c.name }; list += c }
        }
        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host].orEmpty().filter { it.matches(url) }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .cookieJar(cookies)
        .build()

    suspend fun fetch(url: String): FetchResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.5")
            .build()
        val started = System.currentTimeMillis()
        client.newCall(request).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val ms = System.currentTimeMillis() - started

            val redirects = mutableListOf<String>()
            var prior = resp.priorResponse
            while (prior != null) {
                redirects.add(0, "${prior.code} ${prior.request.url} → ${prior.header("Location")}")
                prior = prior.priorResponse
            }

            val contentType = resp.header("Content-Type")
            val charset = pickCharset(contentType, bytes)
            val body = String(bytes, charset)

            FetchResult(
                requestUrl = url,
                finalUrl = resp.request.url.toString(),
                code = resp.code,
                message = resp.message,
                protocol = resp.protocol.toString(),
                contentType = contentType,
                charset = charset.name(),
                bytes = bytes.size,
                ms = ms,
                redirects = redirects,
                requestHeaders = resp.request.headers.toString().trim(),
                responseHeaders = resp.headers.toString().trim(),
                body = body,
            )
        }
    }

    /** Header charset, else <meta charset> / XML encoding, else UTF-8. Many SEFAZ pages are ISO-8859-1. */
    private fun pickCharset(contentType: String?, bytes: ByteArray): Charset {
        val fromHeader = contentType?.let { Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        val fromDoc = Regex("(?:charset|encoding)\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
        for (name in listOfNotNull(fromHeader, fromDoc)) {
            try { return Charset.forName(name) } catch (_: Exception) { }
        }
        return Charsets.UTF_8
    }
}
