package com.gtek.gtekreceipt

import android.net.Uri

/** What we can tell from the QR text alone, before calling SEFAZ. */
data class QrInfo(
    val raw: String,
    val url: String?,
    val accessKey: String?,
    val keyCheckDigitOk: Boolean?,
    val lines: List<String>,
    val warnings: List<String>,
)

object Nfce {
    private val UF = mapOf(
        "11" to "RO", "12" to "AC", "13" to "AM", "14" to "RR", "15" to "PA", "16" to "AP", "17" to "TO",
        "21" to "MA", "22" to "PI", "23" to "CE", "24" to "RN", "25" to "PB", "26" to "PE", "27" to "AL",
        "28" to "SE", "29" to "BA", "31" to "MG", "32" to "ES", "33" to "RJ", "35" to "SP", "41" to "PR",
        "42" to "SC", "43" to "RS", "50" to "MS", "51" to "MT", "52" to "GO", "53" to "DF",
    )

    fun parse(rawText: String): QrInfo {
        val raw = rawText.trim()
        val lines = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val isHttp = Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(raw)
        if (!isHttp) warnings += "The QR text is not a web link, so it is not an NFC-e QR code (or it is a different kind of receipt code)."

        var key: String? = null
        if (isHttp) {
            val uri = Uri.parse(raw)
            lines += "Host: ${uri.host}"
            lines += "Path: ${uri.path}"
            if (raw.startsWith("http://", ignoreCase = true)) lines += "Uses plain http (not https)."

            val p = safeQuery(uri, "p")
            if (p != null) {
                // v2/v3: p=<key>|<version>|<environment>|...
                val parts = p.split('|')
                lines += "QR parameter p has ${parts.size} parts: ${parts.joinToString(" | ")}"
                key = parts.getOrNull(0)?.let { Regex("\\d{44}").find(it)?.value }
                parts.getOrNull(1)?.let { lines += "QR version: $it" }
                parts.getOrNull(2)?.let { lines += "Environment (tpAmb): $it ${environmentName(it)}"; if (it == "2") warnings += "tpAmb=2 means a TEST (homologação) receipt. The production SEFAZ page won't have it." }
                if (parts.size >= 8) lines += "Looks like an offline (contingência) QR: day=${parts[3]}, value=${parts[4]}"
            } else {
                // v1: ?chNFe=...&nVersao=100&tpAmb=1&...
                val names = try { uri.queryParameterNames } catch (_: Exception) { emptySet() }
                if (names.isEmpty()) warnings += "The link has no query parameters (no p= or chNFe=)."
                for (n in names) lines += "Param $n = ${safeQuery(uri, n)}"
                key = safeQuery(uri, "chNFe")?.let { Regex("\\d{44}").find(it)?.value }
                safeQuery(uri, "tpAmb")?.let { if (it == "2") warnings += "tpAmb=2 means a TEST (homologação) receipt." }
            }
        }
        if (key == null) key = Regex("\\d{44}").find(raw)?.value

        var dvOk: Boolean? = null
        if (key == null) {
            warnings += "No 44-digit access key (chave de acesso) found in the QR text."
        } else {
            dvOk = checkDigitOk(key)
            lines += ""
            lines += "Access key: ${key.chunked(4).joinToString(" ")}"
            val uf = key.substring(0, 2)
            lines += "  State (cUF $uf): ${UF[uf] ?: "unknown code"}"
            lines += "  Issued: 20${key.substring(2, 4)}-${key.substring(4, 6)}"
            val c = key.substring(6, 20)
            lines += "  Issuer CNPJ: ${c.substring(0, 2)}.${c.substring(2, 5)}.${c.substring(5, 8)}/${c.substring(8, 12)}-${c.substring(12)}"
            val model = key.substring(20, 22)
            lines += "  Model: $model ${when (model) { "65" -> "(NFC-e)"; "55" -> "(NF-e)"; "59" -> "(CF-e SAT)"; else -> "(?)" }}"
            lines += "  Series: ${key.substring(22, 25).trimStart('0').ifEmpty { "0" }}  Number: ${key.substring(25, 34).trimStart('0')}"
            lines += "  Emission type (tpEmis): ${key[34]} ${if (key[34] == '1') "(normal)" else if (key[34] == '9') "(offline contingency)" else ""}"
            lines += "  Check digit: ${if (dvOk) "OK" else "WRONG"}"
            if (!dvOk) warnings += "The access key's check digit is wrong. The QR may have been misread."
            if (model != "65") warnings += "Model $model is not an NFC-e (65)."
        }

        return QrInfo(raw, if (isHttp) raw else null, key, dvOk, lines, warnings)
    }

    private fun safeQuery(uri: Uri, name: String): String? =
        try { uri.getQueryParameter(name) } catch (_: Exception) { null }

    private fun environmentName(v: String) = when (v) { "1" -> "(production)"; "2" -> "(test / homologação)"; else -> "" }

    /** Modulo-11 check digit of the 44-digit key, weights 2..9 from the right. */
    fun checkDigitOk(key: String): Boolean {
        if (key.length != 44 || key.any { !it.isDigit() }) return false
        var weight = 2
        var sum = 0
        for (i in 42 downTo 0) {
            sum += (key[i] - '0') * weight
            weight = if (weight == 9) 2 else weight + 1
        }
        val r = sum % 11
        val dv = if (r < 2) 0 else 11 - r
        return dv == key[43] - '0'
    }

    private val ENTITIES = mapOf("nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'")

    fun htmlToText(html: String): String {
        var s = html
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(tr|div|p|li|h\\d|table)>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
        s = s.replace(Regex("&#(\\d+);")) { it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: it.value }
            .replace(Regex("&#x([0-9a-fA-F]+);")) { it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value }
            .replace(Regex("&([a-zA-Z]+);")) { ENTITIES[it.groupValues[1].lowercase()] ?: it.value }
        return s.replace(Regex("[ \\t\\u00A0]+"), " ")
            .replace(Regex("\\n\\s*"), "\n")
            .trim()
    }
}
