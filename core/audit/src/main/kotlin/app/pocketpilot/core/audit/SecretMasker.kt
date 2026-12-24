package app.pocketpilot.core.audit

/** Masks secrets written inline in text, such as a token in a shell command or a log line. */
object SecretMasker {
    /** A key word, then its value; `Authorization: Bearer <token>` masks the token, not just the word Bearer. */
    private val BEARER =
        Regex(
            "(?i)(bearer|token|authorization|password|passwd|secret|api[_-]?key)([\"']?\\s*[:=]\\s*[\"']?|\\s+)(?:bearer\\s+)?[^\\s\"',;]+",
        )

    /** A JSON web token: three base64url parts joined by dots, the first two starting with an encoded `{"`. */
    private val JWT = Regex("eyJ[A-Za-z0-9_\\-]*\\.[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]*")
    private val LONG_SECRET = Regex("\\b[A-Za-z0-9_\\-]{40,}\\b")

    fun mask(text: String): String =
        text
            .replace(BEARER) { "${it.groupValues[1]}${it.groupValues[2]}[masked]" }
            .replace(JWT, "[masked]")
            .replace(LONG_SECRET, "[masked]")
}
