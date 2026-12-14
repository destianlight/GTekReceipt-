package com.gtek.gtekreceipt

import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** An error from one step, written so it can be read on the phone and pasted into a chat. */
data class StepError(val step: String, val error: Throwable) {
    fun short(): String = buildString {
        appendLine("✖ $step failed")
        appendLine()
        appendLine(chain(error))
        hint(error)?.let { appendLine(); appendLine("What it probably means: $it") }
    }.trim()

    fun full(): String = short() + "\n\nStack trace:\n" + error.stackTraceToString()

    companion object {
        fun chain(t: Throwable): String {
            val seen = mutableSetOf<Throwable>()
            val sb = StringBuilder()
            var cur: Throwable? = t
            var first = true
            while (cur != null && seen.add(cur)) {
                sb.append(if (first) "" else "Caused by: ")
                sb.appendLine("${cur.javaClass.name}: ${cur.message ?: "(no message)"}")
                first = false
                cur = cur.cause
            }
            return sb.toString().trim()
        }

        fun hint(t: Throwable): String? {
            val seen = mutableSetOf<Throwable>()
            var cur: Throwable? = t
            while (cur != null && seen.add(cur)) {
                when (cur) {
                    is UnknownHostException -> return "The phone could not look up the site's address. Check mobile data / Wi-Fi, or the link's host is wrong."
                    is SocketTimeoutException -> return "The site didn't answer in time. SEFAZ sites can be slow, and some ignore connections from outside Brazil."
                    is ConnectException -> return "The connection was refused or couldn't be made. The site may be down, or it blocks your network or country."
                    is SocketException -> if (cur.message?.contains("reset", true) == true)
                        return "The server cut the connection on purpose (connection reset). On SEFAZ sites with bot protection this means the request didn't look like a real browser."
                    is SSLPeerUnverifiedException, is SSLHandshakeException, is CertPathValidatorException, is CertificateException ->
                        return "Secure-connection (SSL certificate) problem. Some SEFAZ sites use certificates Android doesn't trust by default. The full error above says which."
                    is FileNotFoundException, is SecurityException -> return "Android wouldn't let the app read that file. Try picking it again, or share it into the app from the gallery."
                    is OutOfMemoryError -> return "The image is too big for the phone's memory. Try a smaller photo or a screenshot."
                }
                cur = cur.cause
            }
            return null
        }
    }
}
