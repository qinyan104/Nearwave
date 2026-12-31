package com.hx.phonesync.protocol

import android.net.Uri

data class PairPayload(
    val ip: String,
    val port: Int,
    val code: String,
    val fingerprintPrefix: String
)

object PairUriParser {
    private const val SCHEME = "nearwave"
    private const val HOST = "pair"
    private const val DEFAULT_PAIR_PORT = 48193

    fun parse(raw: String?): PairPayload? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return null
        if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        if (!HOST.equals(uri.host, ignoreCase = true)) return null

        val ip = uri.getQueryParameter("ip")?.trim().orEmpty()
        val code = uri.getQueryParameter("code")?.trim().orEmpty()
        if (ip.isEmpty() || code.length != 6 || !code.all { it.isDigit() }) {
            return null
        }
        val port = uri.getQueryParameter("port")?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: DEFAULT_PAIR_PORT
        val fp = uri.getQueryParameter("fp")?.trim().orEmpty()
        return PairPayload(ip = ip, port = port, code = code, fingerprintPrefix = fp)
    }
}
