package com.actionanand.ar.dropboxsync

internal object OAuthPolicy {
    const val callbackTimeoutMillis = 900_000L
    val requiredScopes = setOf("account_info.read", "files.metadata.read", "files.content.read", "files.content.write")

    fun check(
        expectedKey: String,
        returnedKey: String?,
        hasRefreshToken: Boolean,
        grantedScopes: Set<String>,
        ageMillis: Long,
    ): SyncError? = when {
        returnedKey == null -> SyncError.AUTHORIZATION_CANCELLED
        returnedKey != expectedKey || !hasRefreshToken || ageMillis !in 0L..callbackTimeoutMillis ||
            !grantedScopes.containsAll(requiredScopes) -> SyncError.AUTHORIZATION_REQUIRED
        else -> null
    }
}
