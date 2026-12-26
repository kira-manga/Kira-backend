package me.manga.kira.backend.complaint.domain

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Exact byte-length-framed v1 request digests matching kira-app's Complaint*Fingerprint classes
 * verbatim, plus deterministic framing for admin idempotency keys.
 */
object ComplaintFingerprints {
    private const val PREFIX = "kira-complaint-request-fingerprint"
    private const val VERSION = 1
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun ownerCreate(
        dataScopeId: UUID,
        clientId: UUID,
        type: ComplaintType,
        subject: String,
        body: String,
        appVersion: String?,
        osVersion: String?,
        manufacturer: String?,
        deviceModel: String?,
    ): String = digest {
        field(PREFIX)
        writeInt(VERSION)
        field("POST")
        field("/api/v1/complaints")
        field("OWNER_CREATE")
        field(dataScopeId.toString())
        writeInt(1)
        field(clientId.toString())
        field(type.name)
        field(subject)
        field(body)
        field(appVersion)
        field(osVersion)
        field(manufacturer)
        field(deviceModel)
        field(null)
    }

    fun ownerReply(
        dataScopeId: UUID,
        parentId: UUID,
        clientId: UUID,
        body: String,
        appVersion: String?,
        osVersion: String?,
        manufacturer: String?,
        deviceModel: String?,
    ): String = digest {
        field(PREFIX)
        writeInt(VERSION)
        field("POST")
        field("/api/v1/complaints/{id}/replies")
        field("OWNER_REPLY")
        field(dataScopeId.toString())
        writeInt(2)
        field(parentId.toString())
        field(clientId.toString())
        field(body)
        field(appVersion)
        field(osVersion)
        field(manufacturer)
        field(deviceModel)
        field(null)
    }

    fun ownerEdit(dataScopeId: UUID, targetId: UUID, subject: String?, body: String, precondition: String): String = digest {
        field(PREFIX)
        writeInt(VERSION)
        field("PATCH")
        field("/api/v1/complaints/{id}/content")
        field("OWNER_EDIT")
        field(dataScopeId.toString())
        writeInt(1)
        field(targetId.toString())
        field(subject)
        field(body)
        field(precondition)
    }

    fun ownerDelete(dataScopeId: UUID, targetId: UUID, precondition: String): String = digest {
        field(PREFIX)
        writeInt(VERSION)
        field("DELETE")
        field("/api/v1/complaints/{id}")
        field("OWNER_DELETE")
        field(dataScopeId.toString())
        writeInt(1)
        field(targetId.toString())
        field(precondition)
    }

    fun adminMutation(
        operation: String,
        dataScopeId: UUID,
        targetIds: List<String>,
        precondition: String?,
        payloadParts: List<String?>,
    ): String = digest {
        field(PREFIX)
        writeInt(VERSION)
        field("ADMIN")
        field(operation)
        field(dataScopeId.toString())
        writeInt(targetIds.size)
        targetIds.forEach { field(it) }
        field(precondition)
        writeInt(payloadParts.size)
        payloadParts.forEach { field(it) }
    }

    private fun digest(build: DataOutputStream.() -> Unit): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.build() }
        val raw = bytes.toByteArray()
        return try {
            encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(raw))
        } finally {
            raw.fill(0)
        }
    }

    private fun DataOutputStream.field(value: String?) {
        if (value == null) {
            writeInt(-1)
        } else {
            val encoded = value.toByteArray(StandardCharsets.UTF_8)
            writeInt(encoded.size)
            write(encoded)
        }
    }
}
