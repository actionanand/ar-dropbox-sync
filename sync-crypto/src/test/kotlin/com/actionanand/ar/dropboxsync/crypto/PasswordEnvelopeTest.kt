package com.actionanand.ar.dropboxsync.crypto

import kotlin.test.*

class PasswordEnvelopeTest {
    private val password = "Bättery 雲 notes 🌿".toCharArray()
    private val bytes = "independent sample records".toByteArray()
    private val limit = 2048L

    @Test fun passwordPolicy() {
        assertFalse(PasswordEnvelope.validNewPassword("too short".toCharArray()))
        assertFalse(PasswordEnvelope.validNewPassword(" ".repeat(12).toCharArray()))
        assertTrue(PasswordEnvelope.validNewPassword(password))
    }

    @Test fun roundTripWithUnicodePassword() {
        val envelope = PasswordEnvelope.encrypt(bytes, password, limit)
        assertTrue(PasswordEnvelope.recognizes(envelope))
        assertContentEquals(bytes, PasswordEnvelope.decrypt(envelope, password, limit))
    }

    @Test fun saltAndNonceDifferForIdenticalData() {
        val first = PasswordEnvelope.encrypt(bytes, password, limit)
        val second = PasswordEnvelope.encrypt(bytes, password, limit)
        assertFalse(first.copyOfRange(13, 29).contentEquals(second.copyOfRange(13, 29)))
        assertFalse(first.copyOfRange(29, 41).contentEquals(second.copyOfRange(29, 41)))
        assertContentEquals(PasswordEnvelope.decrypt(first, password, limit), PasswordEnvelope.decrypt(second, password, limit))
    }

    @Test fun wrongPasswordFailsAuthentication() {
        val envelope = PasswordEnvelope.encrypt(bytes, password, limit)
        verifyFailure(PasswordEnvelope.Reason.AUTHENTICATION) {
            PasswordEnvelope.decrypt(envelope, "a different password".toCharArray(), limit)
        }
    }

    @Test fun tamperedCiphertextAndAuthenticatedHeaderFail() {
        val envelope = PasswordEnvelope.encrypt(bytes, password, limit)
        for (position in listOf(13, 29, envelope.lastIndex)) {
            val changed = envelope.copyOf()
            changed[position] = (changed[position].toInt() xor 1).toByte()
            verifyFailure(PasswordEnvelope.Reason.AUTHENTICATION) {
                PasswordEnvelope.decrypt(changed, password, limit)
            }
        }
    }

    @Test fun invalidVersionsAndKdfParametersFailBeforeDecrypt() {
        val envelope = PasswordEnvelope.encrypt(bytes, password, limit)
        for (position in listOf(8, 9)) {
            val changed = envelope.copyOf().also { it[position] = 127 }
            verifyFailure(PasswordEnvelope.Reason.UNSUPPORTED) {
                PasswordEnvelope.decrypt(changed, password, limit)
            }
        }
    }

    @Test fun oversizedAndTruncatedEnvelopesAreRejected() {
        val envelope = PasswordEnvelope.encrypt(bytes, password, limit)
        verifyFailure(PasswordEnvelope.Reason.SIZE) { PasswordEnvelope.encrypt(bytes, password, 40) }
        verifyFailure(PasswordEnvelope.Reason.SIZE) { PasswordEnvelope.decrypt(envelope, password, 40) }
        verifyFailure(PasswordEnvelope.Reason.MALFORMED) {
            PasswordEnvelope.decrypt(envelope.copyOf(32), password, limit)
        }
    }

    private inline fun verifyFailure(reason: PasswordEnvelope.Reason, block: () -> Unit) {
        assertEquals(reason, assertFailsWith<PasswordEnvelope.Failure> { block() }.reason)
    }
}
