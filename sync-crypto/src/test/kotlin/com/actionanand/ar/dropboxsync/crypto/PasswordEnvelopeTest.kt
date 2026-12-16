package com.actionanand.ar.dropboxsync.crypto

import kotlin.test.*

class PasswordEnvelopeTest {
    private val password = "Bättery 雲 notes 🌿".toCharArray()
    private val bytes = "independent sample records".toByteArray()
    private val limit = 2048L

    @OptIn(ExperimentalStdlibApi::class)
    @Test fun decryptsIndependentUnicodeCompatibilityVector() {
        val fixture = java.util.Properties().apply {
            requireNotNull(PasswordEnvelopeTest::class.java.getResourceAsStream("/ards-v1-unicode.properties")).use(::load)
        }
        val password = fixture.getProperty("passwordUtf8").hexToByteArray().decodeToString().toCharArray()
        try {
            assertContentEquals(fixture.getProperty("plaintext").hexToByteArray(),
                PasswordEnvelope.decrypt(fixture.getProperty("envelope").hexToByteArray(), password, limit))
        } finally {
            password.fill('\u0000')
        }
    }

    @Test fun passwordPolicy() {
        assertTrue(PasswordEnvelope.validNewPassword("a".toCharArray()))
        assertFalse(PasswordEnvelope.validNewPassword(charArrayOf()))
        assertFalse(PasswordEnvelope.validNewPassword("short".toCharArray(), 12))
        assertTrue(PasswordEnvelope.validNewPassword(password, 12))
        assertTrue(PasswordEnvelope.validNewPassword("x".repeat(300).toCharArray()))
        assertFalse(PasswordEnvelope.validNewPassword("x".repeat(65_508).toCharArray()))
        assertFalse(PasswordEnvelope.validNewPassword("雲".repeat(22_000).toCharArray()))
    }

    @Test fun shortAndLongPasswordsRoundTripWithoutHostMinimum() {
        for (value in listOf("a", "x".repeat(300))) {
            val key = value.toCharArray()
            assertContentEquals(bytes, PasswordEnvelope.decrypt(PasswordEnvelope.encrypt(bytes, key, limit), key, limit))
        }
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

    @OptIn(ExperimentalStdlibApi::class)
    @Test fun ards3CannotContainAnArgzFrameShorterThanAnEmptyGzipMember() {
        val prefix = java.nio.ByteBuffer.allocate(45)
            .put("415244530d0a1a0a".hexToByteArray()).put(3.toByte()).putInt(600_000)
            .position(37).putLong(37).array()
        verifyFailure(PasswordEnvelope.Reason.MALFORMED) {
            PasswordEnvelope.validateStructure(prefix, StreamingEnvelope.storedSize(37), limit, limit)
        }
        java.nio.ByteBuffer.wrap(prefix).putLong(37, 38)
        PasswordEnvelope.validateStructure(prefix, StreamingEnvelope.storedSize(38), limit, limit)
    }

    private inline fun verifyFailure(reason: PasswordEnvelope.Reason, block: () -> Unit) {
        assertEquals(reason, assertFailsWith<PasswordEnvelope.Failure> { block() }.reason)
    }
}
