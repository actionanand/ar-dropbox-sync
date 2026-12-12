package com.actionanand.ar.dropboxsync.crypto

import java.io.ByteArrayOutputStream
import java.util.HexFormat
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StreamingEnvelopeTest {
    private val password = "Sól-सुरक्षित-🔒-backup".toCharArray()
    private val vector = HexFormat.of().parseHex(
        "415244530d0a1a0a02000927c0000102030405060708090a0b0c0d0e0f10111213141516170000000000000015" +
            "3cf3d2e117c32330c6d902264b77dfcfd5995e0882bad74b64a7930187144a965d5a0c3d427ecae9c438f8e399f03283ba9352b735",
    )

    @Test fun readsIndependentUnicodeWebCryptoVector() {
        assertContentEquals("AR Dropbox Sync 🔒\n".toByteArray(), decrypt(vector))
    }

    @Test fun rejectsWrongPasswordAndUnfinishedTerminal() {
        assertEquals(PasswordEnvelope.Reason.AUTHENTICATION, assertFailsWith<PasswordEnvelope.Failure> {
            decrypt(vector, "another password".toCharArray())
        }.reason)
        assertEquals(PasswordEnvelope.Reason.MALFORMED, assertFailsWith<PasswordEnvelope.Failure> {
            decrypt(vector.copyOf(vector.size - 1))
        }.reason)
        val changed = vector.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertEquals(PasswordEnvelope.Reason.AUTHENTICATION, assertFailsWith<PasswordEnvelope.Failure> {
            decrypt(changed)
        }.reason)
    }

    @Test fun rejectsMissingAndSubstitutedSegments() {
        val clear = ByteArray(2 * 1024 * 1024) { (it * 31).toByte() }
        val encrypted = encrypt(clear)
        val record = 1024 * 1024 + 16
        val extent = 45 + record
        assertEquals(PasswordEnvelope.Reason.MALFORMED, assertFailsWith<PasswordEnvelope.Failure> {
            decrypt(encrypted.copyOfRange(0, 45) + encrypted.copyOfRange(extent, encrypted.size))
        }.reason)
        encrypted.copyInto(encrypted, 45, extent, extent + record)
        assertEquals(PasswordEnvelope.Reason.AUTHENTICATION, assertFailsWith<PasswordEnvelope.Failure> {
            decrypt(encrypted)
        }.reason)
    }

    @Test fun checksCancellationBetweenRecords() {
        var checkpoints = 0
        assertFailsWith<CancellationException> {
            val clear = ByteArray(2 * 1024 * 1024)
            StreamingEnvelope.encrypt(clear.inputStream(), clear.size.toLong(), ByteArrayOutputStream(), password,
                Long.MAX_VALUE) { if (++checkpoints == 3) throw CancellationException() }
        }
    }

    private fun encrypt(clear: ByteArray) = ByteArrayOutputStream().also {
        StreamingEnvelope.encrypt(clear.inputStream(), clear.size.toLong(), it, password, Long.MAX_VALUE)
    }.toByteArray()

    private fun decrypt(stored: ByteArray, candidate: CharArray = password) = ByteArrayOutputStream().also {
        StreamingEnvelope.decrypt(stored.inputStream(), stored.size.toLong(), it, candidate, Long.MAX_VALUE)
    }.toByteArray()
}
