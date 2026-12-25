package com.actionanand.ar.dropboxsync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalTime
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class LegacyCredentialMapping(
    val preferenceName: String,
    val valueKey: String,
    val keystoreAlias: String,
)

internal class Credential(val access: String, val refresh: String, val expires: Long?) {
    fun json() = JSONObject().put("access", access).put("refresh", refresh)
        .put("expires", expires ?: JSONObject.NULL)

    companion object {
        fun parse(json: JSONObject) = Credential(
            json.getString("access"), json.getString("refresh"),
            if (json.isNull("expires")) null else json.getLong("expires"),
        )
    }
}

internal class Binding(val credential: Credential?, val account: String, val name: String, val generation: String)

internal class DeviceStore(private val context: Context, private val scope: String) {
    private val root = File(context.noBackupFilesDir, "ar-dropbox-sync/" + scope)
    private val alias = "ar.dropboxsync." + scope

    fun read(name: String): JSONObject? = guarded {
        readBytes(name)?.let { JSONObject(it.toString(Charsets.UTF_8)) }
    }

    fun write(name: String, value: JSONObject) = guarded { writeBytes(name, value.toString().toByteArray()) }

    fun uploadState(account: String): JSONObject? = readSecret("upload-$account")?.let { bytes ->
        guarded {
            try { JSONObject(bytes.toString(Charsets.UTF_8)) } finally { bytes.fill(0) }
        }
    }

    fun saveUploadState(account: String, value: JSONObject) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        try { writeSecret("upload-$account", bytes) } finally { bytes.fill(0) }
    }

    fun clearUploadState(account: String) = guarded {
        val state = file("upload-$account")
        state.delete()
        check(!state.baseFile.exists())
    }

    fun binding(): Binding? = readSecret("session")?.let { bytes ->
        guarded {
            try {
                val json = JSONObject(bytes.toString(Charsets.UTF_8))
                if (json.optBoolean("disconnected")) null else Binding(
                    json.optJSONObject("credential")?.let(Credential::parse),
                    json.getString("account"), json.getString("name"), json.getString("generation"),
                )
            } finally {
                bytes.fill(0)
            }
        }
    }

    fun saveBinding(binding: Binding?) {
        val json = if (binding == null) JSONObject().put("disconnected", true)
        else JSONObject().put("credential", binding.credential?.json() ?: JSONObject.NULL)
            .put("account", binding.account).put("name", binding.name).put("generation", binding.generation)
        val bytes = json.toString().toByteArray()
        try {
            writeSecret("session", bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun wasBound(): Boolean = guarded { readBytes("session") != null }

    fun legacyCredential(mapping: LegacyCredentialMapping): Credential? = guarded {
        val encoded = context.getSharedPreferences(mapping.preferenceName, Context.MODE_PRIVATE)
            .getString(mapping.valueKey, null) ?: return@guarded null
        val ciphertext = Base64.decode(encoded, Base64.NO_WRAP)
        require(ciphertext.size in 29..65536)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(mapping.keystoreAlias, null),
            GCMParameterSpec(128, ciphertext, 0, 12))
        val bytes = cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
        try {
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            Credential(json.getString("accessToken"), json.getString("refreshToken"),
                if (json.isNull("expiresAt")) null else json.getLong("expiresAt"))
        } finally {
            bytes.fill(0)
        }
    }

    fun password(account: String, pending: Boolean = false): CharArray? =
        readPassword((if (pending) "rotation-" else "password-") + account)

    private fun readPassword(name: String): CharArray? = readSecret(name)?.let(::decodePassword)

    private fun decodePassword(bytes: ByteArray): CharArray =
        try {
            val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
            try { CharArray(decoded.remaining()).also(decoded::get) } finally {
                if (decoded.hasArray()) decoded.array().fill('\u0000')
            }
        } finally {
            bytes.fill(0)
        }

    fun savePassword(account: String, password: CharArray, pending: Boolean = false) =
        writePassword((if (pending) "rotation-" else "password-") + account, password)

    private fun writePassword(name: String, password: CharArray) =
        withEncodedPassword(password) { writeSecret(name, it) }

    private inline fun withEncodedPassword(password: CharArray, write: (ByteArray) -> Unit) {
        val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(password))
        val bytes = ByteArray(encoded.remaining()).also(encoded::get)
        try {
            write(bytes)
        } finally {
            bytes.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
        }
    }

    /** The manual manager serializes these transactions across in-process instances. */
    fun <T> withManualLock(action: () -> T): T {
        val lock = guarded {
            check(root.isDirectory || root.mkdirs() || root.isDirectory)
            RandomAccessFile(File(root, "manual-lock"), "rw")
        }
        lock.use { handle ->
            guarded { handle.channel.lock() }.use { return action() }
        }
    }

    fun manualPassword(): CharArray? = guarded {
        val record = readManualRecord() ?: return@guarded null
        val slot = record.first().toInt()
        require(slot in 0..1)
        decodePassword(openSecret("manual-password-$slot", record.copyOfRange(1, record.size), manualAlias(slot)))
    }

    fun hasManualPasswordRecord(): Boolean = File(root, "manual-password").exists()

    fun manualPasswordRevision(): Pair<Long, Long>? = try {
        Os.stat(File(root, "manual-password").path).let { it.st_dev to it.st_ino }
    } catch (_: android.system.ErrnoException) {
        null
    }

    fun saveManualPassword(password: CharArray, reset: Boolean,
        replace: (File, File) -> Unit = { from, to -> Os.rename(from.path, to.path) },
    ) = guarded {
        val previousSlot = if (reset) readManualSlotForReset() else readManualRecord()?.first()?.toInt()
        val slot = if (reset) 1 - (previousSlot ?: 1) else previousSlot ?: 0
        require(slot in 0..1)
        val keyAlias = manualAlias(slot)
        // Reset can recover an invalidated key. The record still points to the previous slot until rename.
        if (reset) keyStore().deleteEntry(keyAlias)
        withEncodedPassword(password) { bytes ->
            val sealed = byteArrayOf(slot.toByte()) + sealSecret("manual-password-$slot", bytes, keyAlias)
            replaceStaged("manual-password", sealed, replace)
        }
    }

    private fun replaceStaged(name: String, bytes: ByteArray, replace: (File, File) -> Unit) {
        val destination = file(name).baseFile
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        val staged = File.createTempFile("$name-", ".new", root)
        try {
            staged.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            replace(staged, destination)
        } finally { staged.delete() }
    }

    private fun readManualSlotForReset(): Int? {
        val record = File(root, "manual-password")
        if (!record.isFile) return null
        return record.inputStream().use { it.read() }.takeIf { it in 0..1 }
    }

    private fun readManualRecord(): ByteArray? {
        val record = File(root, "manual-password")
        if (!record.exists()) return null
        return record.inputStream().use {
            require(it.channel.size() in 30L..65_537L)
            val bytes = ByteArray(it.channel.size().toInt())
            java.io.DataInputStream(it).readFully(bytes)
            require(it.read() == -1)
            bytes
        }
    }

    private fun manualAlias(slot: Int) = "$alias.manual.$slot"

    fun resetPassword(account: String): CharArray? = readPassword("reset-password-$account")
    fun saveResetPassword(account: String, password: CharArray) = writePassword("reset-password-$account", password)

    fun discardUnacceptedResetPassword(account: String) = guarded { file("reset-password-$account").delete() }

    fun saveGuardedPassword(account: String, password: CharArray, commit: (() -> Unit) -> Unit) = guarded {
        val name = "password-$account"
        withEncodedPassword(password) { bytes ->
            replaceStaged(name, sealSecret(name, bytes, alias)) { staged, destination ->
                commit { Os.rename(staged.path, destination.path) }
            }
        }
    }

    fun passwordReset(account: String): PasswordResetState? = guarded {
        val bytes = readBytes("reset-$account", limit = Int.MAX_VALUE) ?: return@guarded null
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        require(json.getInt("version") == 1)
        val path = json.getString("path")
        PasswordResetState(
            reviewed = json.getJSONArray("reviewed").files(),
            candidates = json.getJSONArray("candidates").files(),
            recoveryPath = path,
            emptyLocal = json.getBoolean("empty"),
            attempted = json.optJSONObject("attempted")?.let {
                PendingBackup(path, it.getString("hash"), it.getLong("size"), it.getString("fingerprint"), emptyList())
            },
            recovery = json.optJSONObject("recovery")?.file(),
            deleting = json.optJSONObject("deleting")?.file(),
        ).withVerifiedDeletions(json.optJSONArray("verifiedDeletions")?.files().orEmpty())
    }

    fun savePasswordReset(account: String, state: PasswordResetState, commit: ((() -> Unit) -> Unit)? = null) = guarded {
        val attempt = state.attempted?.let {
            JSONObject().put("hash", it.hash).put("size", it.size).put("fingerprint", it.fingerprint)
        }
        val json = JSONObject().put("version", 1).put("path", state.recoveryPath).put("empty", state.emptyLocal)
            .put("reviewed", state.reviewed.json()).put("candidates", state.candidates.json())
            .put("attempted", attempt).put("recovery", state.recovery?.json()).put("deleting", state.deleting?.json())
            .put("verifiedDeletions", state.verifiedDeletions.json())
        val name = "reset-$account"
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        if (commit == null) writeBytes(name, bytes, limit = Int.MAX_VALUE)
        else replaceStaged(name, bytes) { staged, destination -> commit { Os.rename(staged.path, destination.path) } }
    }

    fun clearPasswordReset(account: String) = guarded {
        val name = "reset-$account"
        file(name).delete()
        check(readBytes(name, limit = Int.MAX_VALUE) == null)
        file("reset-password-$account").delete()
    }

    fun rotationPending(account: String): Boolean = guarded { readBytes("rotation-" + account) != null }
    fun hasPassword(account: String): Boolean = guarded { readBytes("password-" + account) != null }
    fun clearRotation(account: String) = guarded {
        val record = "rotation-" + account
        file(record).delete()
        check(readBytes(record) == null)
    }
    fun encryptionPending(account: String): Boolean = read("encryption-" + account)?.optBoolean("pending") == true
    fun setEncryptionPending(account: String, pending: Boolean) =
        write("encryption-" + account, JSONObject().put("pending", pending))

    fun journal(account: String): SyncJournal = object : SyncJournal {
        private val name = "journal-" + account
        override fun read(): JournalState = guarded {
            val bytes = readBytes(name, limit = Int.MAX_VALUE) ?: return@guarded JournalState()
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            require(json.getInt("version") == 1)
            JournalState(
                baseline = if (json.isNull("baseline")) null else json.getString("baseline"),
                lastSuccessAt = if (json.isNull("lastSuccess")) null else json.getLong("lastSuccess"),
                owned = json.getJSONArray("owned").files(),
                pending = json.optJSONObject("pending")?.let {
                    PendingBackup(it.getString("path"), it.getString("hash"), it.getLong("size"),
                        it.getString("fingerprint"), it.getJSONArray("previous").files(),
                        it.optJSONObject("receipt")?.file(), it.optBoolean("rotation"), it.optBoolean("verifiedRotation"))
                },
                remoteToken = if (json.isNull("remoteToken")) null else json.getString("remoteToken"),
                contestedUploads = json.optJSONArray("contested")?.let { ids ->
                    List(ids.length()) { ids.getString(it) }.toSet()
                }.orEmpty(),
                reviewedConflictToken = if (json.isNull("reviewedConflict")) null else json.getString("reviewedConflict"),
                lastAttemptAt = if (json.isNull("lastAttempt")) null else json.getLong("lastAttempt"),
                lastRestoredAt = if (json.isNull("lastRestored")) null else json.getLong("lastRestored"),
            )
        }

        override fun write(state: JournalState) {
            val pending = state.pending?.let {
                JSONObject().put("path", it.path).put("hash", it.hash).put("size", it.size)
                    .put("fingerprint", it.fingerprint).put("previous", it.previous.json())
                    .put("receipt", it.receipt?.json())
                    .put("rotation", it.rotation)
                    .put("verifiedRotation", it.verifiedRotation)
            }
            val json = JSONObject().put("version", 1).put("baseline", state.baseline ?: JSONObject.NULL)
                .put("lastSuccess", state.lastSuccessAt ?: JSONObject.NULL).put("owned", state.owned.json())
                .put("pending", pending ?: JSONObject.NULL).put("remoteToken", state.remoteToken ?: JSONObject.NULL)
                .put("contested", JSONArray(state.contestedUploads.toList()))
                .put("reviewedConflict", state.reviewedConflictToken ?: JSONObject.NULL)
                .put("lastAttempt", state.lastAttemptAt ?: JSONObject.NULL)
                .put("lastRestored", state.lastRestoredAt ?: JSONObject.NULL)
            guarded { writeBytes(name, json.toString().toByteArray(Charsets.UTF_8), limit = Int.MAX_VALUE) }
        }
    }

    private fun readSecret(name: String): ByteArray? = guarded {
        val bytes = readBytes(name) ?: return@guarded null
        openSecret(name, bytes, alias)
    }

    private fun openSecret(name: String, bytes: ByteArray, keyAlias: String): ByteArray {
        require(bytes.size in 29..65536 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = keyStore().getKey(keyAlias, null) ?: error("Missing vault key")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 1, 12))
        cipher.updateAAD((scope + "/" + name).toByteArray())
        return cipher.doFinal(bytes, 13, bytes.size - 13)
    }

    private fun writeSecret(name: String, bytes: ByteArray) = guarded {
        writeBytes(name, sealSecret(name, bytes, alias))
    }

    private fun sealSecret(name: String, bytes: ByteArray, keyAlias: String): ByteArray {
        val store = keyStore()
        val key = store.getKey(keyAlias, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD((scope + "/" + name).toByteArray())
        require(cipher.iv.size == 12)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(bytes)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[A-Za-z0-9_-]{1,120}")))
        return AtomicFile(File(root, name))
    }

    private fun readBytes(name: String, limit: Int = MAX_RECORD): ByteArray? = try {
        file(name).openRead().use {
            val size = it.channel.size()
            require(size in 1..limit.toLong())
            it.readBytes()
        }
    } catch (error: java.io.FileNotFoundException) {
        if (file(name).baseFile.exists()) throw error
        null
    }

    private fun writeBytes(name: String, bytes: ByteArray, limit: Int = MAX_RECORD) {
        require(bytes.size <= limit)
        check(root.isDirectory || root.mkdirs())
        val atomic = file(name)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }

    private inline fun <T> guarded(action: () -> T): T = try {
        action()
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: BackupAuthorizationRevoked) {
        throw error
    } catch (_: Exception) {
        throw SyncException(SyncError.STORAGE)
    }

    private companion object { const val MAX_RECORD = 8 * 1024 * 1024 }
}

internal fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun BackupSchedule.json(): JSONObject = JSONObject().put("frequency", frequency.name)
    .put("time", time.toString()).put("weekday", weekday.name).put("network", network.name)

internal fun JSONObject.schedule(): BackupSchedule = BackupSchedule(BackupFrequency.valueOf(getString("frequency")),
    LocalTime.parse(getString("time")), DayOfWeek.valueOf(getString("weekday")), BackupNetwork.valueOf(getString("network")))

private fun BackupFile.json() = JSONObject().put("id", id).put("rev", revision).put("path", path)
    .put("size", size).put("hash", contentHash).put("modified", modifiedAtMillis)

private fun JSONObject.file() = BackupFile(getString("id"), getString("rev"), getString("path"), getLong("size"),
    getString("hash"), getLong("modified"))

private fun List<BackupFile>.json() = JSONArray().also { values -> forEach { values.put(it.json()) } }
private fun JSONArray.files() = List(length()) { getJSONObject(it).file() }
