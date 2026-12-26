package me.manga.kira.backend.complaint.domain

import org.springframework.http.HttpStatus
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

class ComplaintDomainException(
    val status: HttpStatus,
    val code: String,
    val messageText: String = "Complaint request refused.",
    val retryAfterSeconds: Long? = null,
) : RuntimeException(code)

object ComplaintTextRules {
    const val LIVE_SCOPE_ID = "00000000-0000-0000-0000-000000000000"
    val ADMIN_MUTABLE_STATUSES = setOf(
        ComplaintStatus.OPEN,
        ComplaintStatus.IN_PROGRESS,
        ComplaintStatus.PLANNED,
        ComplaintStatus.RESOLVED,
        ComplaintStatus.NOT_PLANNED,
    )
    private val CANONICAL_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val UUID_V4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    private val UTC_INSTANT = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,6})?Z$")

    fun isCanonicalUuid(value: String): Boolean = value.length == 36 && CANONICAL_UUID.matches(value)

    fun isUuidV4(value: String): Boolean = value.length == 36 && UUID_V4.matches(value)

    fun isValidScopeId(value: String): Boolean = value == LIVE_SCOPE_ID || isUuidV4(value)

    fun parseCanonicalUuid(value: String): UUID {
        if (!isCanonicalUuid(value)) invalid()
        return UUID.fromString(value)
    }

    fun parseUuidV4(value: String): UUID {
        if (!isUuidV4(value)) invalid()
        return UUID.fromString(value)
    }

    fun parseScopeId(value: String): UUID {
        if (!isValidScopeId(value)) invalid()
        return UUID.fromString(value)
    }

    @Suppress("SwallowedException")
    fun parseUtcInstant(value: String): Instant {
        if (!UTC_INSTANT.matches(value)) invalid()
        return try {
            Instant.parse(value)
        } catch (_: IllegalArgumentException) {
            invalid()
        } catch (_: java.time.format.DateTimeParseException) {
            invalid()
        }
    }

    fun parseActionTagVersion(targetId: UUID, actionTag: String): Long? {
        val prefix = "\"complaint-$targetId-v"
        if (!actionTag.startsWith(prefix) || !actionTag.endsWith("\"")) return null
        val rawVersion = actionTag.substring(prefix.length, actionTag.length - 1)
        if (rawVersion.isEmpty() || rawVersion[0] == '0' || rawVersion.any { it !in '0'..'9' }) return null
        return rawVersion.toLongOrNull()?.takeIf { it >= 1L }
    }

    fun truncateMicros(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)

    fun normalizeSubject(raw: String): String = normalizeText(raw, maxCodePoints = 200, maxBytes = 800, allowEmpty = false)

    fun normalizeBody(raw: String): String = normalizeText(raw, maxCodePoints = 1_000, maxBytes = 4_000, allowEmpty = false)

    fun normalizeClosureReason(raw: String): String = normalizeText(raw, maxCodePoints = 500, maxBytes = 2_000, allowEmpty = false)

    fun normalizeSearchText(raw: String): String = normalizeText(raw, maxCodePoints = 100, maxBytes = 400, allowEmpty = true)

    fun normalizeAppVersion(raw: String): String = normalizeText(raw, maxCodePoints = 64, maxBytes = 256, allowEmpty = true)

    fun normalizeDeviceDetail(raw: String): String = normalizeText(raw, maxCodePoints = 128, maxBytes = 512, allowEmpty = true)

    private fun normalizeText(raw: String, maxCodePoints: Int, maxBytes: Int, allowEmpty: Boolean): String {
        val lineNormalized = raw.replace("\r\n", "\n")
        validateUnicodeAndControls(lineNormalized)
        var start = 0
        var end = lineNormalized.length
        while (start < end && isOuterWhitespace(lineNormalized[start])) start++
        while (end > start && isOuterWhitespace(lineNormalized[end - 1])) end--
        val normalized = lineNormalized.substring(start, end)
        if (!allowEmpty && normalized.isEmpty()) invalid()
        val codePoints = normalized.codePointCount(0, normalized.length)
        val utf8Bytes = normalized.toByteArray(StandardCharsets.UTF_8).size
        if (codePoints > maxCodePoints || utf8Bytes > maxBytes) invalid()
        return normalized
    }

    private fun validateUnicodeAndControls(value: String) {
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            val code = ch.code
            if (ch.isHighSurrogate()) {
                if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) invalid()
                index += 2
            } else if (ch.isLowSurrogate()) {
                invalid()
            } else {
                if (isForbiddenControl(code)) invalid()
                index++
            }
        }
    }

    private fun isForbiddenControl(code: Int): Boolean {
        if (code == 0x09 || code == 0x0a) return false
        return code <= 0x1f || code in 0x7f..0x9f
    }

    private fun isOuterWhitespace(ch: Char): Boolean {
        val code = ch.code
        return code == 0x09 || code == 0x0a || code == 0x20 || code == 0x00a0 || code == 0x1680 ||
            code in 0x2000..0x200a || code == 0x2028 || code == 0x2029 ||
            code == 0x202f || code == 0x205f || code == 0x3000
    }

    private fun invalid(): Nothing = throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
}
