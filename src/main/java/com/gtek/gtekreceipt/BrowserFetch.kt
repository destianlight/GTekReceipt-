package com.gtek.gtekreceipt

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BrowserLoadException(message: String) : IOException(message)

/**
 * Browser mode: opens the QR link in a real (visible) WebView, lets the page's scripts run
 * (bot check, auto-submit form), and reads the final HTML from the page once the receipt shows.
 */
object BrowserFetch {

    /** Set while a browser fetch runs: reads the page right now and finishes with it. */
    private var readNowAction: (() -> Unit)? = null

    /** "Read page now" button: take whatever the browser is showing. */
    fun readNow() {
        readNowAction?.invoke()
    }

    /** The page counts as "the receipt" once one of these is in it. */
    private val RECEIPT_MARKERS = listOf(
        Regex("id=\"Item\\s*\\+", RegexOption.IGNORE_CASE),
        Regex("Valor a pagar", RegexOption.IGNORE_CASE),
        Regex("class=\"txtTopo", RegexOption.IGNORE_CASE),
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetch(
        webView: WebView,
        url: String,
        timeoutMs: Long = 180_000,
        onProgress: (String) -> Unit = {},
    ): FetchResult =
        suspendCancellableCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            val steps = mutableListOf<String>()
            val started = System.currentTimeMillis()
            var done = false
            var lastHtml = ""
            var lastUrl = url
            var mainStatus: Int? = null
            var pagesLoaded = 0

            fun elapsed() = "${System.currentTimeMillis() - started} ms"

            fun result(note: String): FetchResult {
                steps += note
                return FetchResult(
                    mode = "Browser (WebView)",
                    steps = steps.toList(),
                    requestUrl = url,
                    finalUrl = lastUrl,
                    code = mainStatus ?: 0,
                    message = if (mainStatus == null) "(WebView only reports error statuses)" else "",
                    protocol = "WebView",
                    contentType = "text/html (read from the page)",
                    charset = "as shown in the page",
                    bytes = lastHtml.length,
                    ms = System.currentTimeMillis() - started,
                    redirects = emptyList(),
                    requestHeaders = "(sent by WebView: ${webView.settings.userAgentString})",
                    responseHeaders = "(not visible in WebView)",
                    body = lastHtml,
                )
            }

            fun succeed(note: String) {
                if (done) return
                done = true
                readNowAction = null
                main.removeCallbacksAndMessages(null)
                if (cont.isActive) cont.resume(result(note))
            }

            fun fail(message: String) {
                if (done) return
                done = true
                readNowAction = null
                main.removeCallbacksAndMessages(null)
                webView.stopLoading()
                steps += message
                if (cont.isActive) cont.resumeWithException(BrowserLoadException(message + "\n\nSteps:\n" + steps.joinToString("\n")))
            }

            fun grab(then: (String) -> Unit) {
                webView.evaluateJavascript("document.documentElement ? document.documentElement.outerHTML : ''") { json ->
                    val html = try { JSONArray("[$json]").optString(0, "") } catch (_: Exception) { "" }
                    if (html.isNotEmpty() && html != "null") lastHtml = "<!DOCTYPE html>\n$html"
                    webView.url?.let { lastUrl = it }
                    then(lastHtml)
                }
            }

            // Poll the page every 1.5 s after it starts loading, until it looks like the receipt.
            val poll = object : Runnable {
                override fun run() {
                    if (done) return
                    grab { html ->
                        if (RECEIPT_MARKERS.any { it.containsMatchIn(html) }) {
                            succeed("Receipt page reached after ${elapsed()}.")
                        } else if (!done) {
                            main.postDelayed(this, 1500)
                        }
                    }
                }
            }

            // Live counter for the status line.
            val ticker = object : Runnable {
                override fun run() {
                    if (done) return
                    val secs = (System.currentTimeMillis() - started) / 1000
                    onProgress(
                        "Browser: waiting for the receipt… ${secs}s of ${timeoutMs / 1000}s · pages loaded: $pagesLoaded\n" +
                            "When you see the receipt in the browser below, press “Read page now”."
                    )
                    main.postDelayed(this, 1000)
                }
            }
            main.post(ticker)

            readNowAction = {
                main.post {
                    if (!done) {
                        steps += "“Read page now” pressed after ${elapsed()}."
                        grab {
                            val found = RECEIPT_MARKERS.any { m -> m.containsMatchIn(it) }
                            succeed(if (found) "Receipt found in the page." else "Read on request; no receipt markers in the page yet.")
                        }
                    }
                }
            }

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
            }
            webView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, pageUrl: String, favicon: Bitmap?) {
                    steps += "Loading: $pageUrl (${elapsed()})"
                }

                override fun onPageFinished(view: WebView, pageUrl: String) {
                    pagesLoaded += 1
                    lastUrl = pageUrl
                    steps += "Page $pagesLoaded finished: $pageUrl (${elapsed()})"
                    main.removeCallbacks(poll)
                    main.postDelayed(poll, 800)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        fail("Could not load ${request.url}: error ${error.errorCode} ${error.description}")
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (request.isForMainFrame) {
                        mainStatus = errorResponse.statusCode
                        steps += "HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase ?: ""} for ${request.url}"
                    } else {
                        steps += "Sub-resource HTTP ${errorResponse.statusCode}: ${request.url}"
                    }
                }

                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                    handler.cancel()
                    fail("SSL certificate error (${sslName(error.primaryError)}) on ${error.url}")
                }
            }

            cont.invokeOnCancellation {
                main.post {
                    done = true
                    readNowAction = null
                    main.removeCallbacksAndMessages(null)
                    webView.stopLoading()
                }
            }

            // Timeout: report whatever page is showing by then.
            main.postDelayed({
                if (!done) grab { succeed("Stopped waiting after ${timeoutMs / 1000} s. This is the page that was showing (no receipt found in it). You can still press Browser again.") }
            }, timeoutMs)

            // Fresh cookies each time, like a new visit; then load.
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(true)
            cookies.setAcceptThirdPartyCookies(webView, true)
            cookies.removeAllCookies {
                steps += "Cookies cleared, opening $url"
                webView.loadUrl(url)
            }
        }

    private fun sslName(code: Int) = when (code) {
        SslError.SSL_UNTRUSTED -> "untrusted certificate authority"
        SslError.SSL_EXPIRED -> "expired"
        SslError.SSL_IDMISMATCH -> "host name mismatch"
        SslError.SSL_NOTYETVALID -> "not yet valid"
        SslError.SSL_DATE_INVALID -> "invalid date"
        else -> "code $code"
    }
}
