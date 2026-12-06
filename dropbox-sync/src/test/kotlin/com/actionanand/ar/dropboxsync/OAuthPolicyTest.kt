package com.actionanand.ar.dropboxsync

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OAuthPolicyTest {
    private val key = "abcdefghijklmno"
    private val scopes = OAuthPolicy.requiredScopes

    @Test fun acceptsMatchingKeyAndRequiredScopes() {
        assertNull(OAuthPolicy.check(key, key, true, scopes + "files.permanent_delete", 600))
    }

    @Test fun classifiesCancellation() {
        assertEquals(SyncError.AUTHORIZATION_CANCELLED, OAuthPolicy.check(key, null, false, emptySet(), 0))
    }

    @Test fun rejectsUnboundAndIncompleteCallbacks() {
        assertEquals(SyncError.AUTHORIZATION_REQUIRED, OAuthPolicy.check(key, "pqrstuvwxyzabcd", true, scopes, 0))
        assertEquals(SyncError.AUTHORIZATION_REQUIRED, OAuthPolicy.check(key, key, false, scopes, 0))
        assertEquals(SyncError.AUTHORIZATION_REQUIRED, OAuthPolicy.check(key, key, true, scopes - "files.content.write", 0))
    }

    @Test fun rejectsStaleAndFutureCallbacks() {
        assertEquals(SyncError.AUTHORIZATION_REQUIRED,
            OAuthPolicy.check(key, key, true, scopes, OAuthPolicy.callbackTimeoutMillis + 1))
        assertEquals(SyncError.AUTHORIZATION_REQUIRED, OAuthPolicy.check(key, key, true, scopes, -1))
    }
}
