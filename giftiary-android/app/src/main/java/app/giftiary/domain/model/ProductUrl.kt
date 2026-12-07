package app.giftiary.domain.model

import java.net.IDN

/**
 * A product link is a web address a browser can open: http or https, a real host name or IPv4
 * address, an optional port, then any path, query and fragment. It is checked as written and never
 * rewritten, so "example.com" is refused rather than guessed at; nothing is fetched.
 *
 * Other schemes are refused because a link is opened with a tap, and on a shared wishlist someone
 * else's tap: javascript:, file:, intent: and the like must never be offered. A user name before the
 * host ("https://shop.example@evil.example") hides where the link really goes; it is refused because
 * '@' and ':' never pass the host name rules.
 */
object ProductUrl {

    private val webAddress = Regex("""(?i)^https?://([^/?#]*)(.*)$""")
    private val hostAndPort = Regex("""^([^:]+)(?::(\d{1,5}))?$""")
    private val asciiLabel = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$""", RegexOption.IGNORE_CASE)

    fun isValid(url: String): Boolean {
        if (url.any { it.isWhitespace() || it.isISOControl() }) return false
        val match = webAddress.matchEntire(url) ?: return false
        val parts = hostAndPort.matchEntire(match.groupValues[1]) ?: return false
        val port = parts.groupValues[2]
        if (port.isNotEmpty() && port.toInt() !in 1..65535) return false
        return isValidHost(parts.groupValues[1])
    }

    private fun isValidHost(host: String): Boolean {
        // Internationalised names are checked in the form DNS uses; the link itself keeps the original.
        val ascii = try {
            IDN.toASCII(host)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val labels = ascii.split('.')
        if (labels.size < 2 || labels.any { !asciiLabel.matches(it) }) return false
        return if (labels.all { label -> label.all(Char::isDigit) }) {
            labels.size == 4 && labels.all { it.length <= 3 && it.toInt() <= 255 }
        } else {
            // A top-level domain is never all digits.
            !labels.last().all(Char::isDigit)
        }
    }
}
