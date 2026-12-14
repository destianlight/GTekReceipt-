package com.gtek.gtekreceipt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

data class FetchResult(
    /** "Direct" (OkHttp) or "Browser" (WebView). */
    val mode: String,
    /** What happened along the way, in order (GET, POST, page loads…). */
    val steps: List<String>,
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
    /** Real XML (like an nfeProc), not an XHTML page that merely starts with <?xml. */
    val isXml: Boolean
        get() = !body.contains("<html", true) && (
            contentType?.contains("xml", true) == true ||
                body.trimStart().startsWith("<?xml") ||
                body.contains("<nfeProc", true)
            )

    /** True once the page has the receipt in it (items, store header or the amount to pay). */
    val looksLikeReceipt: Boolean
        get() = isXml && body.contains("<det", true) ||
            Regex("id=\"Item\\s*\\+", RegexOption.IGNORE_CASE).containsMatchIn(body) ||
            Regex("class=\"txtTopo", RegexOption.IGNORE_CASE).containsMatchIn(body) ||
            Regex("Valor a pagar", RegexOption.IGNORE_CASE).containsMatchIn(body)

    /** Plain-language notes about what came back. */
    fun analysis(): List<String> {
        val notes = mutableListOf<String>()
        val lower = body.lowercase()
        if (code > 0 && code !in 200..299) notes += "HTTP $code: the server refused or failed. See the body for its message."
        if (isXml) notes += "This is XML." else notes += "This is an HTML page (not XML)."
        Regex("(?is)<title[^>]*>(.*?)</title>").find(body)?.let { notes += "Page title: ${Nfce.htmlToText(it.groupValues[1]).take(120)}" }
        val items = Regex("id=\"Item\\s*\\+\\s*\\d+\"", RegexOption.IGNORE_CASE).findAll(body).count()
        if (!isXml) notes += "Items in the standard RJ/SVRS layout (id=\"Item + n\"): $items"
        if (isXml) notes += "XML items (<det>): ${Regex("<det\\b", RegexOption.IGNORE_CASE).findAll(body).count()}"
        Regex("Valor a pagar[^0-9]{0,200}?([\\d.]+,\\d{2})", RegexOption.IGNORE_CASE).find(Nfce.htmlToText(body))
            ?.let { notes += "Valor a pagar: R$ ${it.groupValues[1]}" }
        if (listOf("g-recaptcha", "grecaptcha", "recaptcha/api.js", "hcaptcha").any { it in lower })
            notes += "The page loads a CAPTCHA (reCAPTCHA/hCaptcha)."
        else if ("recaptcharesponse" in lower)
            notes += "The form has an (empty) recaptchaResponse field, but no CAPTCHA script was loaded."
        if ("/tspd/" in lower)
            notes += "F5 bot-protection script (/TSPD/) on the page: it expects a real browser to run it."
        if (items == 0 && isAutoSubmitShell(body))
            notes += "This is only the auto-submit form. In a browser it POSTs itself and the receipt comes back from that POST."
        if (listOf("não encontrad", "nao encontrad", "inexistente", "não localizad", "nao localizad").any { it in lower })
            notes += "The page says the receipt was not found. It may be too new (wait a few minutes), a test receipt, or the wrong state."
        if (listOf("acesso negado", "access denied", "forbidden", "bloquead").any { it in lower })
            notes += "The page says access is denied/blocked. Some SEFAZ sites block requests from outside Brazil."
        if (body.length < 3000 && "<script" in lower && items == 0 && !isAutoSubmitShell(body))
            notes += "Very short page with scripts: the data may be loaded by JavaScript after the page opens."
        if (redirects.isNotEmpty()) notes += "Followed ${redirects.size} redirect(s)."
        return notes
    }
}

/** The "please wait" page that submits itself with JavaScript (SEFAZ-RJ's QR page does this). */
fun isAutoSubmitShell(body: String): Boolean =
    body.contains("btSubmitQRCode") ||
        (Regex("(?i)\\.click\\(\\)").containsMatchIn(body) && body.contains("<form", true) &&
            !Regex("id=\"Item\\s*\\+", RegexOption.IGNORE_CASE).containsMatchIn(body))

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
        fun clear() = store.clear()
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

    /**
     * Direct mode: GET the QR link. If the answer is the auto-submit form (RJ and others),
     * replay what the browser would do: POST the form with its hidden fields, the values the
     * button's onclick adds, and the session cookie from the GET.
     */
    suspend fun fetchDirect(url: String): FetchResult = withContext(Dispatchers.IO) {
        // Fresh session each time, like a new browser visit.
        cookies.clear()
        val first = get(url, steps = mutableListOf())
        if (!isAutoSubmitShell(first.body)) return@withContext first

        val steps = first.steps.toMutableList()
        val form = Regex("(?is)<form\\b([^>]*)>(.*?)</form>").findAll(first.body)
            .firstOrNull { "btSubmitQRCode" in it.value || "jsfcljs" in it.value }
            ?: return@withContext first.copy(steps = steps + "Auto-submit page, but its <form> could not be found.")
        val formTag = form.groupValues[1]
        val formHtml = form.groupValues[2]

        val action = attr(formTag, "action") ?: ""
        val actionUrl = first.finalUrl.toHttpUrl().resolve(action)
            ?: return@withContext first.copy(steps = steps + "Could not resolve the form action \"$action\".")

        val fields = linkedMapOf<String, String>()
        // Hidden inputs (ViewState, form name, recaptchaResponse…)
        Regex("(?is)<input\\b[^>]*>").findAll(formHtml).forEach { m ->
            val tag = m.value
            if (attr(tag, "type")?.equals("hidden", true) == true) {
                attr(tag, "name")?.let { fields[it] = decodeEntities(attr(tag, "value") ?: "") }
            }
        }
        // Values the hidden button adds in its onclick: mojarra.jsfcljs(form, {'k':'v', ...})
        val onclick = Regex("(?is)<input\\b[^>]*id=\"btSubmitQRCode\"[^>]*>").find(formHtml)
            ?.value?.let { attr(it, "onclick") }?.let { decodeEntities(it) }
        if (onclick != null) {
            val obj = Regex("jsfcljs\\([^{]*\\{(.*?)\\}").find(onclick)?.groupValues?.get(1) ?: ""
            Regex("\\\\?'([^'\\\\]*)\\\\?'\\s*:\\s*\\\\?'([^'\\\\]*)\\\\?'").findAll(obj).forEach {
                fields[it.groupValues[1]] = it.groupValues[2]
            }
        } else {
            fields["btSubmitQRCode"] = "btSubmitQRCode"
        }

        val enc = attr(formTag, "enctype")?.takeIf { it.contains("8859", true) || it.contains("utf", true) }
        val charset = try { if (enc != null) Charset.forName(enc) else Charsets.UTF_8 } catch (_: Exception) { Charsets.UTF_8 }
        val body = FormBody.Builder(charset).apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        steps += "Auto-submit form found → POST $actionUrl (${fields.size} fields, ${charset.name()}): " +
            fields.entries.joinToString(", ") { (k, v) -> "$k=" + (if (v.length > 40) v.take(40) + "…" else v) }

        val post = Request.Builder()
            .url(actionUrl)
            .post(body)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.5")
            .header("Referer", first.finalUrl)
            .header("Origin", "${actionUrl.scheme}://${actionUrl.host}")
            .build()
        try {
            execute(post, url, "Direct (GET + form POST)", steps)
        } catch (e: IOException) {
            throw IOException("The form POST failed. What happened before it:\n" + steps.joinToString("\n"), e)
        }
    }

    private fun get(url: String, steps: MutableList<String>): FetchResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.5")
            .build()
        return execute(request, url, "Direct (GET)", steps)
    }

    private fun execute(request: Request, originalUrl: String, mode: String, steps: MutableList<String>): FetchResult {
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

            steps += "${request.method} ${request.url} → HTTP ${resp.code}, ${bytes.size} bytes, $ms ms" +
                (if (redirects.isNotEmpty()) ", ${redirects.size} redirect(s)" else "")
            return FetchResult(
                mode = mode,
                steps = steps.toList(),
                requestUrl = originalUrl,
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

    private fun attr(tag: String, name: String): String? =
        Regex("(?is)\\b$name\\s*=\\s*(\"([^\"]*)\"|'([^']*)')").find(tag)?.let { m ->
            m.groupValues[2].ifEmpty { m.groupValues[3] }
        }

    private fun decodeEntities(s: String) = s
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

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
