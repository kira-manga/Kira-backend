package me.manga.kira.backend.complaint.application

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.config.KiraComplaintProperties
import me.manga.kira.backend.security.JwtKeyProvider
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class DecodedComplaintCursor(val updatedAt: Instant, val id: UUID)

/**
 * HMAC-SHA256 authenticated pagination cursors (`v1.<payload>.<signature>`) bound to actor,
 * data scope, filter hash, and expiry so cursors cannot be forged or replayed across queries.
 */
@Component
class ComplaintCursorCodec(
    private val keyProvider: JwtKeyProvider,
    private val properties: KiraComplaintProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    fun encode(updatedAt: Instant, id: UUID, dataScopeId: UUID, actorId: UUID, filterHash: String): String {
        val exp = clock.instant().plus(properties.cursorTtl).epochSecond
        val payloadMap = linkedMapOf(
            "u" to ComplaintTextRules.truncateMicros(updatedAt).toString(),
            "i" to id.toString(),
            "s" to dataScopeId.toString(),
            "a" to actorId.toString(),
            "f" to filterHash,
            "e" to exp,
        )
        val payloadBytes = objectMapper.writeValueAsBytes(payloadMap)
        val payload = urlEncoder.encodeToString(payloadBytes)
        val signature = urlEncoder.encodeToString(sign(payload))
        return "v1.$payload.$signature"
    }

    fun decode(raw: String, expectedScopeId: UUID, expectedActorId: UUID, expectedFilterHash: String): DecodedComplaintCursor {
        if (raw.length > MAX_CURSOR_CHARS || !CURSOR_SYNTAX.matches(raw)) invalidCursor()
        val parts = raw.split('.')
        val payloadPart = parts[1]
        val signaturePart = parts[2]
        val actualSig = try {
            urlDecoder.decode(signaturePart)
        } catch (_: IllegalArgumentException) {
            invalidCursor()
        }
        val expectedSig = sign(payloadPart)
        if (actualSig.size != 32 || !MessageDigest.isEqual(actualSig, expectedSig)) invalidCursor()
        val payloadBytes = try {
            urlDecoder.decode(payloadPart)
        } catch (_: IllegalArgumentException) {
            invalidCursor()
        }
        if (payloadBytes.isEmpty() || payloadBytes.size > MAX_PAYLOAD_BYTES) invalidCursor()
        return parsePayload(payloadBytes, expectedScopeId, expectedActorId, expectedFilterHash)
    }

    @Suppress("SwallowedException")
    private fun parsePayload(
        payloadBytes: ByteArray,
        expectedScopeId: UUID,
        expectedActorId: UUID,
        expectedFilterHash: String,
    ): DecodedComplaintCursor {
        val node = try {
            objectMapper.readTree(payloadBytes)
        } catch (_: java.io.IOException) {
            invalidCursor()
        }
        if (!node.isObject) invalidCursor()
        val updatedText = node.path("u").textValue() ?: invalidCursor()
        val idText = node.path("i").textValue() ?: invalidCursor()
        val scopeText = node.path("s").textValue() ?: invalidCursor()
        val actorText = node.path("a").textValue() ?: invalidCursor()
        val filterHash = node.path("f").textValue() ?: invalidCursor()
        val exp = node.path("e").takeIf { it.isIntegralNumber }?.longValue() ?: invalidCursor()
        if (scopeText != expectedScopeId.toString() || actorText != expectedActorId.toString() || filterHash != expectedFilterHash) {
            invalidCursor()
        }
        if (exp < clock.instant().epochSecond) invalidCursor()
        return try {
            DecodedComplaintCursor(
                updatedAt = ComplaintTextRules.parseUtcInstant(updatedText),
                id = ComplaintTextRules.parseCanonicalUuid(idText),
            )
        } catch (_: ComplaintDomainException) {
            invalidCursor()
        }
    }

    private fun sign(payload: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyProvider.secretKey.encoded, "HmacSHA256"))
        mac.update(DOMAIN_SEPARATOR)
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
    }

    private fun invalidCursor(): Nothing = throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR")

    private companion object {
        const val MAX_CURSOR_CHARS = 2_048
        const val MAX_PAYLOAD_BYTES = 512
        val DOMAIN_SEPARATOR = "kira-complaint-cursor-v1:".toByteArray(StandardCharsets.UTF_8)
        val CURSOR_SYNTAX = Regex("^v1\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
        val urlEncoder = Base64.getUrlEncoder().withoutPadding()
        val urlDecoder = Base64.getUrlDecoder()
    }
}
