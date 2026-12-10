package com.synkro.server.ui.pairing

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Canonical cross-app QR pairing URI payload shared with Desktop Client C-05:
 * `synkro://pair?v=1&host=<tailscale-or-local-host>&port=8443&code=<8-char-code>&spki=<url-encoded-sha256:base64url>&name=<url-encoded-device-name>`
 */
data class QrPairingPayload(
    val version: Int = CURRENT_VERSION,
    val host: String,
    val port: Int,
    val code: String,
    val spki: String,
    val name: String,
) {
    companion object {
        const val CURRENT_VERSION: Int = 1
    }
}

object QrPairingUri {
    private const val PREFIX = "synkro://pair?"

    fun build(payload: QrPairingPayload): String {
        require(payload.version >= 1) { "QR pairing URI version must be >= 1" }
        require(payload.host.isNotBlank()) { "host must not be blank" }
        require(payload.port in 1..65535) { "port must be in 1..65535" }
        require(payload.code.isNotBlank()) { "code must not be blank" }
        require(payload.spki.isNotBlank()) { "spki must not be blank" }
        require(payload.name.isNotBlank()) { "name must not be blank" }

        return buildString {
            append(PREFIX)
            append("v=").append(payload.version)
            append("&host=").append(encodeParam(payload.host.trim()))
            append("&port=").append(payload.port)
            append("&code=").append(encodeParam(payload.code.trim()))
            append("&spki=").append(encodeParam(payload.spki.trim()))
            append("&name=").append(encodeParam(payload.name.trim()))
        }
    }

    fun parse(uri: String): QrPairingPayload? {
        if (!uri.startsWith(PREFIX)) return null
        val query = uri.removePrefix(PREFIX)
        if (query.isBlank()) return null

        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = decodeParam(pair.substring(0, idx))
            val value = decodeParam(pair.substring(idx + 1))
            params[key] = value
        }

        val version = params["v"]?.toIntOrNull() ?: return null
        val host = params["host"]?.takeIf { it.isNotBlank() } ?: return null
        val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val code = params["code"]?.takeIf { it.isNotBlank() } ?: return null
        val spki = params["spki"]?.takeIf { it.isNotBlank() } ?: return null
        val name = params["name"]?.takeIf { it.isNotBlank() } ?: return null

        return QrPairingPayload(
            version = version,
            host = host,
            port = port,
            code = code,
            spki = spki,
            name = name,
        )
    }

    private fun encodeParam(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun decodeParam(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
}
