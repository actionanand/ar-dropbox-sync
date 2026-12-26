package com.actionanand.ar.dropboxsync

import android.app.Activity
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

enum class BiometricBackupScope { MANUAL, DROPBOX }

enum class BiometricResetAvailability { HIDDEN, DISABLED, UNAVAILABLE, BUSY, AVAILABLE }

/** Pass a policy only for hosts that support this optional recovery method. */
class BiometricResetPolicy(
    initiallyEnabled: Boolean,
    val allowManual: Boolean = true,
    val allowDropbox: Boolean = true,
    val title: String? = null,
    val description: String? = null,
) {
    private val mutableEnabled = MutableStateFlow(initiallyEnabled)
    val enabled = mutableEnabled.asStateFlow()
    private var request: Any? = null
    private var expiresAt: Long? = null

    /** Forward the host's existing security setting here whenever it changes. */
    @Synchronized
    fun updateEnabled(enabled: Boolean) {
        if (!enabled) request = null
        mutableEnabled.value = enabled
    }

    internal fun allows(scope: BiometricBackupScope) = when (scope) {
        BiometricBackupScope.MANUAL -> allowManual
        BiometricBackupScope.DROPBOX -> allowDropbox
    }

    @Synchronized internal fun begin(): Any? {
        if (expiresAt?.let { SystemClock.elapsedRealtime() >= it } == true) request = null
        if (!enabled.value || request != null) return null
        expiresAt = null
        return Any().also { request = it }
    }

    @Synchronized internal fun issue(expected: Any): Long {
        check(expected)
        return (SystemClock.elapsedRealtime() + 60_000L).also { expiresAt = it }
    }

    @Synchronized internal fun retire(expected: Any) {
        if (request === expected) request = null
    }

    @Synchronized internal fun check(expected: Any) {
        if (!enabled.value || request !== expected) throw BackupAuthorizationRevoked()
    }

    @Synchronized internal fun consume(expected: Any, action: () -> Unit) {
        check(expected)
        request = null
        action()
    }
}

sealed interface BiometricResetAuthentication {
    data class Verified(val authorization: BiometricResetAuthorization) : BiometricResetAuthentication
    data class Unavailable(val reason: BiometricResetAvailability) : BiometricResetAuthentication
    data object Cancelled : BiometricResetAuthentication
    data class Failed(val platformCode: Int) : BiometricResetAuthentication
}

/** A process-local proof for one exact request. Close it when the password dialog is dismissed. */
class BiometricResetAuthorization private constructor(
    internal val host: BackupAuthorization,
    private val policy: BiometricResetPolicy,
    private val request: Any,
    private val target: Any,
    private val review: Any?,
    private val expiresAt: Long,
    private val stillEligible: () -> Boolean,
    private val releaseLifecycle: () -> Unit,
) : AutoCloseable {
    internal fun check(target: Any, review: Any?) {
        host.check()
        checkTarget(target, review)
        policy.check(request)
    }

    private fun checkTarget(target: Any, review: Any?) {
        if (this.target !== target || this.review !== review || SystemClock.elapsedRealtime() >= expiresAt ||
            !stillEligible()) throw BackupAuthorizationRevoked()
    }

    internal fun consume(target: Any, review: Any?, action: () -> Unit) {
        var consumed = false
        try {
            host.commit {
                checkTarget(target, review)
                policy.consume(request) { consumed = true; action() }
            }
        } finally {
            if (consumed) releaseLifecycle()
        }
    }

    override fun close() {
        policy.retire(request)
        releaseLifecycle()
    }

    internal companion object {
        @JvmSynthetic
        fun issue(host: BackupAuthorization, policy: BiometricResetPolicy, request: Any, target: Any,
            review: Any?, releaseLifecycle: () -> Unit = {}, stillEligible: () -> Boolean) =
            BiometricResetAuthorization(host, policy, request, target, review,
                policy.issue(request), stillEligible, releaseLifecycle)
    }
}

/** Foreground AndroidX integration for conventional Android, Compose, and native bridge callers. */
object BackupBiometrics {
    private val authenticator = BiometricManager.Authenticators.BIOMETRIC_STRONG
    // Accessed only from Main. AndroidX supports one prompt callback per Activity.
    private val prompting = java.util.WeakHashMap<FragmentActivity, Any>()

    fun availability(activity: Activity, policy: BiometricResetPolicy?, scope: BiometricBackupScope,
        needsReset: Boolean, busy: Boolean = false): BiometricResetAvailability {
        if (policy == null || !policy.allows(scope) || !needsReset) return BiometricResetAvailability.HIDDEN
        if (!policy.enabled.value) return BiometricResetAvailability.DISABLED
        if (busy) return BiometricResetAvailability.BUSY
        if (activity !is FragmentActivity || BiometricManager.from(activity).canAuthenticate(authenticator) !=
            BiometricManager.BIOMETRIC_SUCCESS) return BiometricResetAvailability.UNAVAILABLE
        return BiometricResetAvailability.AVAILABLE
    }

    internal suspend fun authenticate(
        activity: Activity, policy: BiometricResetPolicy, scope: BiometricBackupScope,
        host: BackupAuthorization, target: Any, review: Any?, needsReset: Boolean, busy: Boolean,
        defaultTitle: String, cancelLabel: String, stillEligible: () -> Boolean,
    ): BiometricResetAuthentication {
        var issued: BiometricResetAuthorization? = null
        try {
            return withContext(Dispatchers.Main.immediate) {
                val availability = availability(activity, policy, scope, needsReset, busy)
                if (availability != BiometricResetAvailability.AVAILABLE)
                    return@withContext BiometricResetAuthentication.Unavailable(availability)
                val owner = activity as FragmentActivity
                if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || owner.supportFragmentManager.isStateSaved)
                    return@withContext BiometricResetAuthentication.Unavailable(BiometricResetAvailability.UNAVAILABLE)
                try { host.check() } catch (_: BackupAuthorizationRevoked) {
                    return@withContext BiometricResetAuthentication.Unavailable(BiometricResetAvailability.DISABLED)
                }
                if (!stillEligible() || prompting.containsKey(owner))
                    return@withContext BiometricResetAuthentication.Unavailable(BiometricResetAvailability.BUSY)
                val request = policy.begin()
                    ?: return@withContext BiometricResetAuthentication.Unavailable(BiometricResetAvailability.BUSY)
                prompting[owner] = request
                var prompt: BiometricPrompt? = null
                val lifecycle = owner.lifecycle
                val main = ContextCompat.getMainExecutor(owner)
                try {
                    suspendCancellableCoroutine<BiometricResetAuthentication> { continuation ->
                        lateinit var observer: DefaultLifecycleObserver
                        fun finish(result: BiometricResetAuthentication) {
                            if (prompting[owner] !== request) return
                            prompting.remove(owner)
                            prompt = null
                            if (result !is BiometricResetAuthentication.Verified) {
                                policy.retire(request)
                                lifecycle.removeObserver(observer)
                            }
                            continuation.resume(result) { _, undelivered, _ ->
                                (undelivered as? BiometricResetAuthentication.Verified)?.authorization?.close()
                            }
                        }
                        observer = object : DefaultLifecycleObserver {
                            override fun onStop(owner: LifecycleOwner) {
                                policy.retire(request)
                                lifecycle.removeObserver(this)
                                val activePrompt = prompt
                                finish(BiometricResetAuthentication.Cancelled)
                                activePrompt?.cancelAuthentication()
                            }
                        }
                        lifecycle.addObserver(observer)
                        continuation.invokeOnCancellation {
                            main.execute {
                                val activePrompt = prompt
                                finish(BiometricResetAuthentication.Cancelled)
                                policy.retire(request)
                                lifecycle.removeObserver(observer)
                                activePrompt?.cancelAuthentication()
                            }
                        }
                        val callback = object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                val authorized = try { host.check(); true } catch (_: BackupAuthorizationRevoked) { false }
                                if (!authorized || !stillEligible() || !policy.enabled.value ||
                                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                    result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL) {
                                    finish(BiometricResetAuthentication.Cancelled)
                                    return
                                }
                                val proof = try {
                                    BiometricResetAuthorization.issue(host, policy, request, target, review,
                                        { main.execute { lifecycle.removeObserver(observer) } }, stillEligible)
                                } catch (_: BackupAuthorizationRevoked) {
                                    finish(BiometricResetAuthentication.Cancelled)
                                    return
                                }
                                issued = proof
                                finish(BiometricResetAuthentication.Verified(proof))
                            }

                            override fun onAuthenticationError(code: Int, message: CharSequence) {
                                finish(when (code) {
                                    BiometricPrompt.ERROR_CANCELED, BiometricPrompt.ERROR_USER_CANCELED,
                                    BiometricPrompt.ERROR_NEGATIVE_BUTTON -> BiometricResetAuthentication.Cancelled
                                    else -> BiometricResetAuthentication.Failed(code)
                                })
                            }
                        }
                        try {
                            if (continuation.isActive) {
                                val requestInfo = BiometricPrompt.PromptInfo.Builder()
                                    .setTitle(policy.title ?: defaultTitle)
                                    .setAllowedAuthenticators(authenticator)
                                    .setNegativeButtonText(cancelLabel)
                                policy.description?.let(requestInfo::setDescription)
                                prompt = BiometricPrompt(owner, main, callback).also { it.authenticate(requestInfo.build()) }
                            }
                        } catch (_: IllegalStateException) {
                            finish(BiometricResetAuthentication.Unavailable(BiometricResetAvailability.UNAVAILABLE))
                        } catch (_: IllegalArgumentException) {
                            finish(BiometricResetAuthentication.Unavailable(BiometricResetAvailability.UNAVAILABLE))
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    policy.retire(request)
                    throw cancelled
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The switch back to the caller can discard a verified result.
            issued?.close()
            throw cancelled
        }
    }
}
