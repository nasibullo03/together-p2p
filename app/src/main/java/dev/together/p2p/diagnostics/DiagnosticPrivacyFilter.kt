package dev.together.p2p.diagnostics

/**
 * Multi-layer privacy filter ensuring diagnostic logs and UI snapshots never record
 * keys, seeds, passphrases, pairing URIs, exact GPS coordinates, .onion hosts, or IP/bridge metadata.
 */
object DiagnosticPrivacyFilter {

    private val PAIR_URI_REGEX = Regex("""tg2p://\S+""", RegexOption.IGNORE_CASE)
    private val ONION_56_REGEX = Regex("""(?<![A-Za-z0-9])([a-z2-7]{56})(?:\.onion)?(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val ONION_SHORT_REGEX = Regex("""(?<![A-Za-z0-9])[a-z2-7]{16,56}\.onion(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val TOR_CLIENT_AUTH_REGEX = Regex("""(?<![A-Za-z0-9_])(?:descriptor:x25519:)?(?:[A-Z2-7]{52}|[a-z2-7]{52})(?![A-Za-z0-9_])""")
    private val OBFS4_LINE_REGEX = Regex(
        """(?i)\b(?:Bridge\s+(?:obfs4|snowflake|webtunnel|meek_lite|(?:\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}|\[[0-9a-fA-F:]+\]):\d{1,5})\b[^\r\n|]*|(?:obfs4|snowflake|webtunnel)\s+(?:\d{1,3}\.\d{1,3}|\S+:\d+|\S*(?:fingerprint|cert|url|ice)=)[^\r\n|]*|bridge\s*[=:]\s*[^\r\n|]+)"""
    )
    private val BRIDGE_PARAM_REGEX = Regex("""(?i)\b(?:cert|iat-mode|fingerprint|url|front|fronts|ice|utls)=[^\s,;|]+""")
    private val IPV4_REGEX = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|[01]?\d\d?)(?::\d{1,5})?\b""")
    private val IPV6_REGEX = Regex(
        """(?<![A-Za-z0-9:.])\[?(?:(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}|(?:[0-9a-fA-F]{1,4}:){1,7}:|(?:[0-9a-fA-F]{1,4}:){1,6}:[0-9a-fA-F]{1,4}|:(?::[0-9a-fA-F]{1,4}){1,7}|::(?:[0-9a-fA-F]{1,4}:){0,5}[0-9a-fA-F]{1,4}|[0-9a-fA-F]{1,4}::(?:[0-9a-fA-F]{1,4}:){0,4}[0-9a-fA-F]{1,4}|(?:[0-9a-fA-F]{1,4}:){1,5}:(?:[0-9a-fA-F]{1,4}:){0,4}[0-9a-fA-F]{1,4}|::)\]?(?::\d{1,5})?(?![A-Za-z0-9:.])"""
    )
    private val COORD_KV_REGEX = Regex(
        """(?i)["']?\b(?:lat|latitude|lng|lon|longitude|latE6|lngE6|baseLatE6|baseLngE6)\b["']?\s*[:=]\s*[+-]?\d+(?:\.\d+)?"""
    )
    private val COORD_PAIR_REGEX = Regex(
        """(?<![\d.])[+-]?(?:[1-8]?\d(?:\.\d{2,})|90(?:\.0{2,}))\s*[,;]\s*[+-]?(?:1[0-7]\d(?:\.\d{2,})|\d{1,2}(?:\.\d{2,})|180(?:\.0{2,}))(?![\d.])|(?<![\d.])[+-]?\d{1,3}\.\d{3,}\s+[+-]?\d{1,3}\.\d{3,}(?![\d.])"""
    )
    private val PEM_KEY_REGEX = Regex("""(?i)-+BEGIN\s+[A-Z0-9\s]*KEY-+[\s\S]*?-+END\s+[A-Z0-9\s]*KEY-+""")
    private val LONG_HEX_REGEX = Regex("""\b[0-9a-fA-F]{32,}\b""")
    private val LONG_B64_REGEX = Regex(
        """(?<![A-Za-z0-9_.])(?=[A-Za-z0-9+/_-]*(?:[0-9][A-Za-z0-9+/_-]*[A-Za-z]|[A-Za-z][A-Za-z0-9+/_-]*[0-9]|[+/]))(?![A-Za-z0-9+/_-]*worker-\d)[A-Za-z0-9+/_-]{36,}={0,2}(?![A-Za-z0-9_=])"""
    )
    private val FORBIDDEN_SECRET_LABEL_REGEX = Regex(
        """(?i)["']?\b(?:pairRootSecret|ed25519PrivateSeed|edSeedB64|x25519Private|xPrivB64|caPriv|caPrivB64|dbPassphrase|dbPassphraseB64|onionSeed32|pendingSelfNonceB64|partnerClientAuthPriv|auth_private|hs_ed25519_secret_key|passphrase|secretKey|privateKey|clientAuthKey|pin|password)\b["']?\s*[=:]\s*(?:\[[^\]\r\n]{1,1024}\]|"[^"\r\n]*"|'[^'\r\n]*'|\S+)"""
    )

    fun sanitizeText(raw: String): String {
        if (raw.isBlank()) return ""
        val pemCleaned = PEM_KEY_REGEX.replace(raw, "[KEY_PEM_REDACTED]")
        return pemCleaned.lines().joinToString("\n") { sanitizeSingleLine(it) }.trim()
    }

    private fun sanitizeSingleLine(line: String): String {
        if (line.isBlank()) return line.trim()
        var out = line
        out = PAIR_URI_REGEX.replace(out, "[PAIR_URI_REDACTED]")
        out = FORBIDDEN_SECRET_LABEL_REGEX.replace(out, "[SECRET_REDACTED]")
        out = COORD_KV_REGEX.replace(out, "[COORD_REDACTED]")
        out = COORD_PAIR_REGEX.replace(out, "[COORD_REDACTED]")
        out = OBFS4_LINE_REGEX.replace(out, "[BRIDGE_REDACTED]")
        out = BRIDGE_PARAM_REGEX.replace(out, "[BRIDGE_PARAM_REDACTED]")
        out = ONION_56_REGEX.replace(out, "[ONION_REDACTED]")
        out = ONION_SHORT_REGEX.replace(out, "[ONION_REDACTED]")
        out = TOR_CLIENT_AUTH_REGEX.replace(out, "[ONION_AUTH_REDACTED]")
        out = IPV4_REGEX.replace(out) { m ->
            if (isAllowedLoopbackOrAnyV4(m.value)) m.value else "[IP_REDACTED]"
        }
        out = IPV6_REGEX.replace(out) { m ->
            if (isAllowedLoopbackV6(m.value)) m.value else "[IP6_REDACTED]"
        }
        out = LONG_HEX_REGEX.replace(out, "[HEX_REDACTED]")
        out = LONG_B64_REGEX.replace(out, "[TOKEN_REDACTED]")
        return out.trim()
    }

    fun sanitizeToken(raw: String): String {
        val sanitized = sanitizeText(raw.replace('\r', ' ').replace('\n', ' '))
        return sanitized.trim().replace(Regex("""[^A-Za-z0-9_.\-:\[\]]"""), "_").take(64).ifBlank { "UNKNOWN" }
    }

    fun sanitizeStackTrace(throwable: Throwable): String {
        val cls = throwable.javaClass.name
        val safeMsg = sanitizeText(throwable.message.orEmpty()).replace('\r', ' ').replace('\n', ' ').take(160)
        val frames = throwable.stackTrace.take(12).joinToString(" <- ") { el ->
            "${el.className.substringAfterLast('.')}.${el.methodName}:${el.lineNumber}"
        }
        return "$cls($safeMsg) @ $frames"
    }

    fun formatAccuracyBand(accuracyMeters: Float): String = when {
        !accuracyMeters.isFinite() || accuracyMeters < 0f -> "invalid"
        accuracyMeters <= 25f -> "<=25m"
        accuracyMeters <= 100f -> "25-100m"
        else -> ">100m"
    }

    /**
     * Secondary verification gate run before diagnostic ZIP export.
     * Returns list of leak rule names matched inside raw text, if any.
     */
    fun detectPotentialLeaks(content: String): List<String> {
        val reasons = mutableListOf<String>()
        if (PEM_KEY_REGEX.containsMatchIn(content)) reasons += "PEM_PRIVATE_KEY"
        if (PAIR_URI_REGEX.containsMatchIn(content)) reasons += "PAIR_URI"
        if (ONION_56_REGEX.containsMatchIn(content) || ONION_SHORT_REGEX.containsMatchIn(content)) reasons += "ONION_ADDRESS"
        if (TOR_CLIENT_AUTH_REGEX.containsMatchIn(content)) reasons += "TOR_CLIENT_AUTH"
        if (COORD_KV_REGEX.containsMatchIn(content) || COORD_PAIR_REGEX.containsMatchIn(content)) reasons += "GPS_COORDINATE"
        if (FORBIDDEN_SECRET_LABEL_REGEX.containsMatchIn(content)) reasons += "SECRET_LABEL"
        if (OBFS4_LINE_REGEX.containsMatchIn(content) || BRIDGE_PARAM_REGEX.containsMatchIn(content)) reasons += "BRIDGE_LINE"
        if (IPV4_REGEX.findAll(content).any { !isAllowedLoopbackOrAnyV4(it.value) }) reasons += "PUBLIC_IP"
        if (IPV6_REGEX.findAll(content).any { !isAllowedLoopbackV6(it.value) }) reasons += "PUBLIC_IPV6"
        if (LONG_HEX_REGEX.containsMatchIn(content)) reasons += "LONG_HEX_TOKEN"
        if (LONG_B64_REGEX.containsMatchIn(content)) reasons += "LONG_BASE64_TOKEN"
        return reasons
    }

    private fun isAllowedLoopbackOrAnyV4(raw: String): Boolean {
        val host = raw.substringBefore(':')
        return host == "127.0.0.1" || host == "0.0.0.0"
    }

    private fun isAllowedLoopbackV6(raw: String): Boolean {
        val core = if (raw.startsWith('[')) {
            raw.substringAfter('[').substringBefore(']')
        } else {
            raw
        }
        return core.equals("::1", ignoreCase = true)
    }
}
