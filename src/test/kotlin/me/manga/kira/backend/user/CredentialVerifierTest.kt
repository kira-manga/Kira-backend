package me.manga.kira.backend.user

import me.manga.kira.backend.user.application.CredentialVerifier
import me.manga.kira.backend.user.domain.Role
import me.manga.kira.backend.user.domain.User
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import org.springframework.security.crypto.password.PasswordEncoder
import java.time.Instant
import java.util.UUID

class CredentialVerifierTest {
    @Test
    fun `unknown disabled and enabled candidates each perform one hash verification`() {
        val encoder = RecordingPasswordEncoder()
        val verifier = CredentialVerifier(encoder)
        val disabled = user(enabled = false, hash = "disabled-real-hash")
        val enabled = user(enabled = true, hash = "enabled-real-hash")

        assertNull(verifier.verify("submitted password", null))
        assertNull(verifier.verify("submitted password", disabled))
        assertSame(enabled, verifier.verify("submitted password", enabled))

        assertEquals(listOf("decoy-hash", "decoy-hash", "enabled-real-hash"), encoder.verifiedHashes)
    }

    @Test
    fun `passwords exceeding 72 utf8 bytes fail closed without invoking encoder`() {
        val encoder = RecordingPasswordEncoder()
        val verifier = CredentialVerifier(encoder)
        val enabled = user(enabled = true, hash = "enabled-real-hash")

        assertNull(verifier.verify("a".repeat(73), enabled))
        assertNull(verifier.verify("é".repeat(37), enabled))
        assertEquals(emptyList<String>(), encoder.verifiedHashes)

        val bcrypt = PasswordEncoderFactories.createDelegatingPasswordEncoder()
        val bcryptVerifier = CredentialVerifier(bcrypt)
        val exact72 = "x".repeat(72)
        val bcryptUser = user(enabled = true, hash = checkNotNull(bcrypt.encode(exact72)))
        assertSame(bcryptUser, bcryptVerifier.verify(exact72, bcryptUser))
        assertNull(bcryptVerifier.verify("x".repeat(73), bcryptUser))
        assertNull(bcryptVerifier.verify("é".repeat(40), bcryptUser))
    }

    private fun user(enabled: Boolean, hash: String) = User(
        id = UUID.randomUUID(),
        email = "reader@example.com",
        passwordHash = hash,
        role = Role.USER,
        enabled = enabled,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    private class RecordingPasswordEncoder : PasswordEncoder {
        val verifiedHashes = mutableListOf<String>()

        override fun encode(rawPassword: CharSequence?): String = "decoy-hash"

        override fun matches(rawPassword: CharSequence?, encodedPassword: String?): Boolean {
            verifiedHashes += checkNotNull(encodedPassword)
            return encodedPassword == "enabled-real-hash"
        }
    }
}
