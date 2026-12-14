package com.gtek.gtekreceipt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.webkit.WebView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var btnPick: Button
    private lateinit var txtStatus: TextView
    private lateinit var txtError: TextView
    private lateinit var imgPreview: ImageView
    private lateinit var sectionQr: View
    private lateinit var imgQr: ImageView
    private lateinit var txtQrRaw: TextView
    private lateinit var txtQrInfo: TextView
    private lateinit var lblDecodeLog: View
    private lateinit var txtDecodeLog: TextView
    private lateinit var btnFetchDirect: Button
    private lateinit var btnFetchBrowser: Button
    private lateinit var webView: WebView
    private lateinit var btnReadNow: Button
    private lateinit var sectionFetch: View
    private lateinit var txtFetchSummary: TextView
    private lateinit var txtBody: TextView
    private lateinit var btnToggle: Button
    private lateinit var sectionReport: View

    // State for the report
    private var imageInfo: String? = null
    private var search: QrSearch? = null
    private var qrInfo: QrInfo? = null
    private var fetch: FetchResult? = null
    private var lastError: StepError? = null
    private var showRaw = false
    private var job: Job? = null

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) setStatus("No image picked.") else onImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPick = findViewById(R.id.btnPick)
        txtStatus = findViewById(R.id.txtStatus)
        txtError = findViewById(R.id.txtError)
        imgPreview = findViewById(R.id.imgPreview)
        sectionQr = findViewById(R.id.sectionQr)
        imgQr = findViewById(R.id.imgQr)
        txtQrRaw = findViewById(R.id.txtQrRaw)
        txtQrInfo = findViewById(R.id.txtQrInfo)
        lblDecodeLog = findViewById(R.id.lblDecodeLog)
        txtDecodeLog = findViewById(R.id.txtDecodeLog)
        btnFetchDirect = findViewById(R.id.btnFetchDirect)
        btnFetchBrowser = findViewById(R.id.btnFetchBrowser)
        webView = findViewById(R.id.webView)
        btnReadNow = findViewById(R.id.btnReadNow)
        btnReadNow.setOnClickListener { BrowserFetch.readNow() }
        sectionFetch = findViewById(R.id.sectionFetch)
        txtFetchSummary = findViewById(R.id.txtFetchSummary)
        txtBody = findViewById(R.id.txtBody)
        btnToggle = findViewById(R.id.btnToggle)
        sectionReport = findViewById(R.id.sectionReport)

        btnPick.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<Button>(R.id.btnCopyQr).setOnClickListener { qrInfo?.let { copy("QR text", it.raw) } }
        findViewById<Button>(R.id.btnOpenQr).setOnClickListener { openInBrowser() }
        btnFetchDirect.setOnClickListener { onFetch(browser = false) }
        btnFetchBrowser.setOnClickListener { onFetch(browser = true) }
        findViewById<Button>(R.id.btnCopyBody).setOnClickListener { fetch?.let { copy(if (it.isXml) "XML" else "HTML", it.body) } }
        findViewById<Button>(R.id.btnCopyText).setOnClickListener { fetch?.let { copy("Text", if (it.isXml) it.body else Nfce.htmlToText(it.body)) } }
        btnToggle.setOnClickListener { showRaw = !showRaw; renderBody() }
        findViewById<Button>(R.id.btnCopyReport).setOnClickListener { copy("Report", report()) }
        findViewById<Button>(R.id.btnShareReport).setOnClickListener { shareReport() }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri != null) onImage(uri) else showError(StepError("Receiving the shared image", IllegalArgumentException("The share had no image in it.")))
    }

    // ---------- Step 1: image → QR ----------

    private fun onImage(uri: Uri) {
        job?.cancel()
        resetAll()
        setStatus("Reading the image…")
        btnPick.isEnabled = false
        job = lifecycleScope.launch {
            val image = try {
                withContext(Dispatchers.IO) { Images.load(contentResolver, uri) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                btnPick.isEnabled = true
                showError(StepError("Loading the image", t))
                return@launch
            }
            imageInfo = image.describe()
            imgPreview.setImageBitmap(image.bitmap)
            imgPreview.visibility = View.VISIBLE
            setStatus("Looking for the QR code… (${image.describe()})")

            val result = try {
                QrFinder.find(image.bitmap)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                btnPick.isEnabled = true
                showError(StepError("Searching for the QR code", t))
                return@launch
            }
            btnPick.isEnabled = true
            search = result
            showDecodeLog(result)

            val found = result.found
            if (found == null) {
                val reason = if (result.errors.isNotEmpty()) {
                    "The QR decoders reported errors (see the list below). First one:\n" + StepError.chain(result.errors.first())
                } else {
                    "Neither ML Kit nor ZXing found a QR code, on the whole image or in any part of it.\n\n" +
                        "Try: a sharper photo, the QR filling more of the picture, no glare, or a screenshot of just the QR."
                }
                showError(StepError("Finding a QR code", NoQrFound(reason)))
                return@launch
            }
            showQr(image.bitmap, found)
        }
    }

    private class NoQrFound(message: String) : Exception(message)

    private fun showDecodeLog(result: QrSearch) {
        lblDecodeLog.visibility = View.VISIBLE
        txtDecodeLog.visibility = View.VISIBLE
        txtDecodeLog.text = result.attempts.joinToString("\n")
        sectionReport.visibility = View.VISIBLE
    }

    private fun showQr(image: Bitmap, found: QrFound) {
        val info = Nfce.parse(found.text)
        qrInfo = info

        sectionQr.visibility = View.VISIBLE
        imgQr.setImageBitmap(found.box?.let { cropPadded(image, it) } ?: image)
        txtQrRaw.text = found.text
        txtQrInfo.text = buildString {
            appendLine("Found by: ${found.method}")
            appendLine()
            info.lines.forEach { appendLine(it) }
            if (info.warnings.isNotEmpty()) {
                appendLine()
                info.warnings.forEach { appendLine("⚠ $it") }
            }
        }.trim()

        setFetchEnabled(info.url != null)
        setStatus(
            if (info.url != null) "QR code found. Try “Direct” and “Browser” below to get the receipt."
            else "QR code found, but it is not a web link, so there is nothing to fetch."
        )
    }

    private fun cropPadded(src: Bitmap, box: Rect): Bitmap {
        val pad = (maxOf(box.width(), box.height()) * 0.1f).toInt()
        val r = Rect(box.left - pad, box.top - pad, box.right + pad, box.bottom + pad)
        if (!r.intersect(0, 0, src.width, src.height) || r.width() < 4 || r.height() < 4) return src
        return Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
    }

    private fun openInBrowser() {
        val url = qrInfo?.url ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            showError(StepError("Opening the link in a browser", t))
        }
    }

    // ---------- Step 2: QR link → SEFAZ ----------

    private fun setFetchEnabled(on: Boolean) {
        btnFetchDirect.isEnabled = on
        btnFetchBrowser.isEnabled = on
    }

    private fun onFetch(browser: Boolean) {
        val url = qrInfo?.url ?: return
        job?.cancel()
        clearError()
        fetch = null
        sectionFetch.visibility = View.GONE
        setFetchEnabled(false)
        btnPick.isEnabled = false
        val modeName = if (browser) "Browser" else "Direct"
        if (browser) {
            webView.visibility = View.VISIBLE
            btnReadNow.visibility = View.VISIBLE
        } else {
            webView.stopLoading()
            webView.visibility = View.GONE
        }
        setStatus("$modeName: contacting SEFAZ…\n$url")
        job = lifecycleScope.launch {
            try {
                val r = if (browser) BrowserFetch.fetch(webView, url, onProgress = { setStatus(it) }) else Sefaz.fetchDirect(url)
                fetch = r
                showFetch(r)
                val gotReceipt = r.looksLikeReceipt
                setStatus(
                    when {
                        gotReceipt -> "$modeName: receipt page received (${r.bytes} characters in ${r.ms} ms)."
                        r.code in 200..299 || r.code == 0 -> "$modeName: SEFAZ answered, but it isn't the receipt page. See the notes below."
                        else -> "$modeName: SEFAZ answered with an error: HTTP ${r.code} ${r.message}"
                    }
                )
                if (r.code > 0 && r.code !in 200..299) {
                    showError(StepError("Getting the SEFAZ page", HttpError(r.code, r.message, Nfce.htmlToText(r.body).take(400))), keepStatus = true)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                showError(StepError("Getting the SEFAZ page", t))
            } finally {
                btnReadNow.visibility = View.GONE
                setFetchEnabled(true)
                btnPick.isEnabled = true
                sectionReport.visibility = View.VISIBLE
            }
        }
    }

    private class HttpError(code: Int, message: String, bodyStart: String) :
        Exception("HTTP $code $message\nStart of the page:\n$bodyStart")

    private fun showFetch(r: FetchResult) {
        sectionFetch.visibility = View.VISIBLE
        txtFetchSummary.text = buildString {
            appendLine("Mode: ${r.mode}")
            appendLine(if (r.looksLikeReceipt) "✔ This is the receipt page." else "✖ This is NOT the receipt page.")
            appendLine("HTTP ${if (r.code > 0) r.code.toString() else "-"} ${r.message}  ·  ${r.protocol}  ·  ${r.ms} ms")
            appendLine("Type: ${r.contentType ?: "(none)"}  ·  read as ${r.charset}")
            appendLine("Size: ${r.bytes} bytes")
            if (r.finalUrl != r.requestUrl) appendLine("Ended at: ${r.finalUrl}")
            r.redirects.forEach { appendLine("Redirect: $it") }
            appendLine()
            appendLine("Steps:")
            r.steps.forEach { appendLine("  $it") }
            appendLine()
            r.analysis().forEach { appendLine("• $it") }
        }.trim()
        showRaw = r.isXml
        renderBody()
    }

    private fun renderBody() {
        val r = fetch ?: return
        val shown = if (showRaw || r.isXml) r.body else Nfce.htmlToText(r.body)
        val limit = 60_000
        txtBody.text = if (shown.length > limit) shown.take(limit) + "\n\n… (${shown.length - limit} more characters, use Copy to get everything)" else shown
        btnToggle.text = if (showRaw) "Show as text" else "Show raw"
        btnToggle.isEnabled = !r.isXml
    }

    // ---------- Errors, copy, report ----------

    private fun showError(e: StepError, keepStatus: Boolean = false) {
        lastError = e
        Log.e(TAG, e.full())
        txtError.text = e.short()
        txtError.visibility = View.VISIBLE
        if (!keepStatus) setStatus("Something went wrong. The details are in red below; “Copy full report” gives everything.")
        sectionReport.visibility = View.VISIBLE
    }

    private fun clearError() {
        lastError = null
        txtError.visibility = View.GONE
    }

    private fun resetAll() {
        clearError()
        imageInfo = null; search = null; qrInfo = null; fetch = null
        imgPreview.visibility = View.GONE
        sectionQr.visibility = View.GONE
        lblDecodeLog.visibility = View.GONE
        txtDecodeLog.visibility = View.GONE
        sectionFetch.visibility = View.GONE
        sectionReport.visibility = View.GONE
        setFetchEnabled(false)
        webView.stopLoading()
        webView.visibility = View.GONE
    }

    private fun setStatus(s: String) { txtStatus.text = s }

    private fun copy(label: String, text: String) {
        val max = 500_000 // the clipboard fails on very large text
        val clip = if (text.length > max) text.take(max) + "\n… (cut at $max characters)" else text
        try {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, clip))
            Toast.makeText(this, "$label copied (${clip.length} characters)", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            showError(StepError("Copying to the clipboard", t), keepStatus = true)
        }
    }

    private fun shareReport() {
        val text = report().let { if (it.length > 90_000) it.take(90_000) + "\n… (cut; use Copy full report for everything)" else it }
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "GTek-Recibo QR report")
                putExtra(Intent.EXTRA_TEXT, text)
            }, "Share report"))
        } catch (t: Throwable) {
            showError(StepError("Sharing the report", t), keepStatus = true)
        }
    }

    private fun report(): String = buildString {
        appendLine("GTek-Recibo QR test report")
        appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine()
        appendLine("== Image ==")
        appendLine(imageInfo ?: "(none)")
        search?.let { s ->
            appendLine()
            appendLine("== QR search ==")
            s.attempts.forEach { appendLine(it) }
            s.errors.forEach { appendLine(); appendLine(it.stackTraceToString()) }
        }
        qrInfo?.let { q ->
            appendLine()
            appendLine("== QR ==")
            appendLine(q.raw)
            q.lines.forEach { appendLine(it) }
            q.warnings.forEach { appendLine("WARNING: $it") }
        }
        fetch?.let { r ->
            appendLine()
            appendLine("== SEFAZ (${r.mode}) ==")
            appendLine(if (r.looksLikeReceipt) "Receipt page: YES" else "Receipt page: NO")
            r.steps.forEach { appendLine("step: $it") }
            appendLine()
            appendLine("Request for ${r.requestUrl}")
            appendLine(r.requestHeaders)
            appendLine()
            appendLine("== SEFAZ response ==")
            appendLine("HTTP ${r.code} ${r.message} (${r.protocol}), ${r.bytes} bytes, ${r.ms} ms, charset ${r.charset}")
            appendLine("Final URL: ${r.finalUrl}")
            r.redirects.forEach { appendLine("Redirect: $it") }
            appendLine(r.responseHeaders)
            appendLine()
            r.analysis().forEach { appendLine("* $it") }
            appendLine()
            appendLine("== Body ==")
            appendLine(r.body)
        }
        lastError?.let {
            appendLine()
            appendLine("== Error ==")
            appendLine(it.full())
        }
    }

    companion object {
        private const val TAG = "GTekRecibo"
    }
}
