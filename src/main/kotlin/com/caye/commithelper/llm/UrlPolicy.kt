package com.caye.commithelper.llm

import com.caye.commithelper.i18n.CommitHelperBundle
import java.net.URI

/**
 * Base URL safety: HTTPS for remote hosts, plain HTTP only for loopback (localhost / 127.0.0.1 / ::1).
 * This is what lets the Ollama and LM Studio presets use their default localhost URLs without
 * opening the door to cleartext requests to arbitrary hosts.
 */
object UrlPolicy {

    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1")

    fun isAllowed(baseUrl: String): Boolean {
        val uri = try {
            URI(baseUrl.trim())
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host.isBlank()) return false
        return when (scheme) {
            "https" -> true
            "http" -> host in LOOPBACK_HOSTS || isIpv4Loopback(host)
            else -> false
        }
    }

    private fun isIpv4Loopback(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4 || parts[0] != "127") return false
        return parts.all { part -> part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && part.toInt() in 0..255 }
    }

    fun requireAllowed(baseUrl: String) {
        if (!isAllowed(baseUrl)) {
            throw LlmException(CommitHelperBundle.message("error.llm.insecureUrl", baseUrl.trim()))
        }
    }
}
