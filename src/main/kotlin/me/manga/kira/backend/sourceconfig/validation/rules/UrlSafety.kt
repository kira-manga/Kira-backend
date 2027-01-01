package me.manga.kira.backend.sourceconfig.validation.rules

import me.manga.kira.backend.sourceconfig.validation.Findings
import me.manga.kira.backend.sourceconfig.validation.ValidationCodes
import java.net.URI

/**
 * Strict absolute-URI safety and ASCII DNS/IP host checks for **published** URL/host values
 * (PLAN §8 rule 32c + Phase 1 engine parity). Pure JDK ([URI]); framework-free.
 */
internal object UrlSafety {

    fun check(rawUrl: String, path: String, findings: Findings, allowedSchemes: Set<String> = setOf("http", "https")) {
        val uri =
            try {
                URI(rawUrl)
            } catch (_: Exception) {
                findings.error(ValidationCodes.URL_INVALID, path, "Not a valid absolute URL.")
                return
            }

        val scheme = uri.scheme?.lowercase()
        if (scheme == null || scheme !in allowedSchemes) {
            findings.error(
                ValidationCodes.URL_SCHEME_INVALID,
                path,
                "URL scheme must be one of ${allowedSchemes.sorted()}.",
            )
        }
        if (uri.rawAuthority != null && uri.host == null) {
            findings.error(ValidationCodes.URL_INVALID, path, "Not a valid absolute URL authority.")
            return
        }
        if (uri.host.isNullOrBlank()) {
            findings.error(ValidationCodes.URL_HOST_MISSING, path, "URL must have a non-empty host.")
        }
        if (uri.userInfo != null) {
            findings.error(ValidationCodes.URL_USERINFO_FORBIDDEN, path, "URL must not contain user-info.")
        }
        if (uri.fragment != null) {
            findings.error(ValidationCodes.URL_FRAGMENT_FORBIDDEN, path, "URL must not contain a fragment.")
        }
    }

    /**
     * Strict ASCII DNS or canonical IPv4 bare host (no scheme, path, port, trailing dot,
     * query/fragment/userinfo/percent/underscore/whitespace/control characters, or Unicode).
     */
    fun isStrictBareHost(host: String): Boolean {
        if (host.isEmpty() || host.endsWith('.') || hasDisallowedHostChar(host)) return false
        if (isCanonicalIpv4(host)) return true
        if (!isAsciiDnsName(host)) return false
        return !hasNumericLastLabel(host)
    }

    /**
     * Bare ASCII DNS domain suffix with at least 2 labels (e.g. `mangalik.net`).
     * Rejects wildcards, schemes, ports, paths, trailing/leading dots, underscores, non-ASCII,
     * single-label TLDs, and IP literals.
     */
    fun isValidDomainSuffix(suffix: String): Boolean {
        if (suffix.isEmpty() || suffix.endsWith('.') || hasDisallowedHostChar(suffix) || '*' in suffix) {
            return false
        }
        if (!isAsciiDnsName(suffix) || isCanonicalIpv4(suffix)) return false
        val labels = suffix.split('.')
        if (labels.size < 2) return false
        return !hasNumericLastLabel(suffix)
    }

    /**
     * True iff [rawUrl] is a clean signed HTTPS origin (https scheme, strict ASCII DNS/IP host,
     * optional valid port, no userinfo/query/fragment, no path beyond optional trailing `/`).
     */
    fun isValidSignedHttpsOrigin(rawUrl: String): Boolean {
        if (rawUrl.isEmpty() || '#' in rawUrl || rawUrl.any { it.isWhitespace() || it.code <= 0x20 || it.code in 0x7F..0x9F || it in "\\\"<>^`{|}" }) {
            return false
        }
        val uri =
            try {
                URI(rawUrl)
            } catch (_: Exception) {
                return false
            }
        val rawAuthority = uri.rawAuthority ?: return false
        val host = uri.host ?: return false
        val validScheme = uri.scheme?.lowercase() == "https"
        val validAuthority = '@' !in rawAuthority && '%' !in rawAuthority && uri.userInfo == null
        val validPort = uri.port == -1 || uri.port in 1..65_535
        val validPath = uri.rawPath.isNullOrEmpty() || uri.rawPath == "/"
        val validQueryAndFragment = uri.rawQuery == null && uri.rawFragment == null
        return validScheme && validAuthority && validPort && validPath && validQueryAndFragment && isStrictBareHost(host)
    }

    private fun hasDisallowedHostChar(value: String): Boolean = value.any { ch ->
        ch in ":/?#@\\%_" || ch.isWhitespace() || ch.code <= 0x20 || ch.code >= 0x7F
    }

    private fun isAsciiDnsName(host: String): Boolean = host.length in 1..253 &&
        !host.startsWith('.') &&
        !host.endsWith('.') &&
        host.split('.').all { label ->
            label.length in 1..63 &&
                label.first().isAsciiAlnum() &&
                label.last().isAsciiAlnum() &&
                label.all { it.isAsciiAlnum() || it == '-' }
        }

    private fun hasNumericLastLabel(host: String): Boolean {
        val lastLabel = host.substringAfterLast('.').lowercase()
        return lastLabel.all { it in '0'..'9' } ||
            (lastLabel.startsWith("0x") && lastLabel.length > 2 && lastLabel.drop(2).all { it.isAsciiHex() })
    }

    private fun isCanonicalIpv4(host: String): Boolean {
        if (host.startsWith('.') || host.endsWith('.') || host.count { it == '.' } != 3) return false
        val octets = host.split('.')
        return octets.size == 4 &&
            octets.all { octet ->
                octet.length in 1..3 &&
                    octet.all { it in '0'..'9' } &&
                    (octet.length == 1 || octet.first() != '0') &&
                    (octet.toIntOrNull() ?: 256) <= 255
            }
    }

    private fun Char.isAsciiAlnum(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    private fun Char.isAsciiHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
