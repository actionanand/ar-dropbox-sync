package com.actionanand.ar.dropboxsync

import com.dropbox.core.DbxRequestConfig
import com.dropbox.core.http.HttpRequestor
import com.dropbox.core.v2.DbxClientV2
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** Runs the real Dropbox SDK serializer and transport against scripted responses without a network. */
internal class RecoveryProviderFixture : HttpRequestor() {
    data class Stored(val metadata: JSONObject, val bytes: ByteArray)

    val files = linkedMapOf<String, Stored>()
    val uploadBodies = mutableListOf<ByteArray>()
    val uploadArguments = mutableListOf<JSONObject>()
    var failBeforeCommit = false
    var loseCommitResponse = false
    var accountCalls = 0
    var listCalls = 0
    var sessionCalls = 0
    var downloadCalls = 0
    var revokeCalls = 0
    var account = "dbid:fixture-account".padEnd(40, '0')
    var onAccount: (() -> Response?)? = null
    var onList: (() -> Response?)? = null
    var onUpload: (() -> Response?)? = null
    var onDownload: (() -> Response?)? = null

    fun client() = DbxClientV2(DbxRequestConfig.newBuilder("ar-recovery-test").withHttpRequestor(this).build(), "fixture")

    fun json(body: JSONObject, status: Int = 200, headers: Map<String, List<String>> = emptyMap()) =
        Response(status, body.toString().byteInputStream(), headers)

    fun failure(status: Int, tag: String, retryAfter: Int? = null): Response = json(
        JSONObject().put("error_summary", "$tag/").put("error", JSONObject().put(".tag", tag)),
        status, retryAfter?.let { mapOf("retry-after" to listOf(it.toString())) }.orEmpty(),
    )

    fun seed(path: String, bytes: ByteArray): Stored {
        val normalized = path.lowercase()
        val revision = (files.values.size + uploadBodies.size + 1).toString(16).padStart(12, '0')
        val entry = Stored(JSONObject().put(".tag", "file").put("name", path.substringAfterLast('/'))
            .put("path_lower", normalized).put("path_display", path).put("id", files[normalized]?.metadata?.getString("id") ?: "id:$path")
            .put("rev", revision).put("size", bytes.size).put("content_hash", DropboxContentHash.of(bytes))
            .put("client_modified", "2025-01-01T00:00:00Z").put("server_modified", "2025-01-01T00:00:00Z"), bytes)
        files[normalized] = entry
        return entry
    }

    override fun doGet(url: String, headers: Iterable<Header>): Response = error("Unexpected GET")
    override fun startPut(url: String, headers: Iterable<Header>): Uploader = error("Unexpected PUT")

    override fun startPost(url: String, headers: Iterable<Header>): Uploader = object : Uploader() {
        private val contents = ByteArrayOutputStream()
        override fun getBody() = contents
        override fun close() = Unit
        override fun abort() = Unit
        override fun finish(): Response {
            val body = contents.toByteArray()
            val arguments = headers.firstOrNull { it.key.equals("Dropbox-API-Arg", true) }?.value
            return respond(url.substringAfter("/2/"), if (arguments != null) JSONObject(arguments)
                else if (body.firstOrNull() == '{'.code.toByte()) JSONObject(body.decodeToString()) else JSONObject(), body)
        }
    }

    private fun respond(route: String, arguments: JSONObject, body: ByteArray): Response = when (route) {
        "users/get_current_account" -> {
            accountCalls++
            onAccount?.invoke() ?: json(JSONObject()
                .put("account_id", account).put("name", JSONObject().put("given_name", "Fixture").put("surname", "Account")
                    .put("familiar_name", "Fixture").put("display_name", "Fixture Account").put("abbreviated_name", "FA"))
                .put("email", "fixture@example.invalid").put("email_verified", true).put("disabled", false)
                .put("locale", "en").put("referral_link", "https://example.invalid").put("is_paired", false)
                .put("account_type", JSONObject().put(".tag", "basic"))
                .put("root_info", JSONObject().put(".tag", "user").put("root_namespace_id", "1").put("home_namespace_id", "1")))
        }
        "auth/token/revoke" -> {
            revokeCalls++
            Response(200, "null".byteInputStream(), emptyMap())
        }
        "files/list_folder" -> {
            listCalls++
            onList?.invoke() ?: json(JSONObject().put("entries", JSONArray(files.values.map { it.metadata }))
                .put("cursor", "fixture-cursor").put("has_more", false))
        }
        "files/get_metadata" -> json(files.values.single { it.metadata.getString("id") == arguments.getString("path") }.metadata)
        "files/upload" -> {
            uploadArguments += arguments
            uploadBodies += body
            val early = onUpload?.invoke()
            if (early != null) early else {
                if (failBeforeCommit) throw IOException("Fixture interrupted before commit")
                val metadata = seed(arguments.getString("path"), body).metadata
                if (loseCommitResponse) throw IOException("Fixture interrupted after commit")
                json(metadata)
            }
        }
        "files/download" -> {
            downloadCalls++
            onDownload?.invoke() ?: run {
                val entry = files.values.single { "rev:" + it.metadata.getString("rev") == arguments.getString("path") }
                Response(200, entry.bytes.inputStream(), mapOf("dropbox-api-result" to listOf(entry.metadata.toString())))
            }
        }
        else -> {
            if (route.startsWith("files/upload_session/")) sessionCalls++
            error("Unexpected Dropbox fixture route: $route")
        }
    }
}
