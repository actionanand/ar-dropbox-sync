# Optional biometric password reset in 1.6.0

Omit `BiometricResetPolicy` if the host has no biometric recovery feature. For an opted-in host, initialize the policy from the existing app security preference and call `updateEnabled` each time it changes. A disabled preference, missing enrollment or unavailable strong authentication disables the action. Use `allowManual` and `allowDropbox` to control credential scopes independently. Apps without configuration retain their existing flows.

| Property | Type | Required | Default | Supported behavior and purpose |
| --- | --- | --- | --- | --- |
| Policy registration | `BiometricResetPolicy?` | Optional | Absent | Omit to hide biometric reset. |
| `initiallyEnabled` | `Boolean` | When registering | None | Initializes eligibility from the host preference. Forward later changes with `updateEnabled`. |
| `allowManual` | `Boolean` | Optional | `true` | Includes the independent manual backup credential. |
| `allowDropbox` | `Boolean` | Optional | `true` | Includes the Dropbox account credential with its existing reset review. |
| `title` | `String?` | Optional | `null` | Overrides the native prompt title with host-localized text. |
| `description` | `String?` | Optional | `null` | Supplies optional host-localized context in the prompt. |

The native prompt uses stable AndroidX Biometric 1.1.0 and requires a resumed `FragmentActivity` on Android API 26 or later. It requests `BIOMETRIC_STRONG` with a cancel action. The prompt does not accept device PIN or other device credentials. The host can supply a localized title and description in the policy. The Compose overloads include English, Tamil and Sanskrit labels, unavailable states and the existing password rules and confirmation UI. Web biometric reset is unsupported.

The prompt grants a capability for one exact native request, original host session, credential scope and dataset. Dropbox also binds the grant to the verified account and the exact reset review. Close the capability when the dialog is dismissed. The capability expires after 60 seconds and is invalidated by backgrounding, canceled ownership, revocation, or disabling the host preference. A failed or canceled prompt leaves credentials untouched. When biometric lockout is reported, the user can use the existing recovery flow or retry when strong authentication becomes available.

```kotlin
import com.actionanand.ar.dropboxsync.BackupAuthorization
import com.actionanand.ar.dropboxsync.BackupAuthorizationCoordinator
import com.actionanand.ar.dropboxsync.BiometricResetPolicy

class BackupSecurity(biometricsEnabled: Boolean) {
    private val coordinator = BackupAuthorizationCoordinator()
    var current: BackupAuthorization? = null
        private set
    val biometric = BiometricResetPolicy(biometricsEnabled)

    fun onDatasetUnlocked() { current = coordinator.authorize() }

    fun onDatasetLockedOrReplaced() {
        coordinator.revoke()
        current = null
    }

    fun onBiometricPreferenceChanged(enabled: Boolean) { biometric.updateEnabled(enabled) }
}
```

Use a separate coordinator for each independently authorized dataset. Capture the current token when the operation starts. The manual manager's guarded `setPassword`, `changePassword` and `resetPassword` overloads coordinate the final atomic replacement with `revoke`. The credential mutex and device file lock are acquired first. The host authorization monitor and, for biometric acceptance, the policy monitor protect only the final commit. Host lock and preference handlers should update the coordinator or policy and return before starting unrelated work.

```kotlin
import android.app.Activity
import androidx.compose.runtime.Composable
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel

@Composable
fun CloudBackupSettings(sync: DropboxSync<*>, activity: Activity, security: BackupSecurity?) {
    if (security == null) {
        DropboxSyncPanel(sync, activity)
    } else {
        DropboxSyncPanel(sync, activity, security.biometric, { security.current })
    }
}
```

For manual Compose controls, the overload accepts the same policy and host-token callback, plus the Activity and existing byte callbacks. An opted-in host with biometrics disabled can use `BackupSecurity(biometricsEnabled = false)`, then forward existing preference changes. Pass a null policy to the manual overload if you only need guarded credential changes.

Headless Android and Capacitor call the same native APIs. Keep the following calls in a foreground native flow and hold the grant only while the matching password entry is active.

```kotlin
import android.app.Activity
import com.actionanand.ar.dropboxsync.AuthorizedBackupPasswordResult
import com.actionanand.ar.dropboxsync.BackupAuthorization
import com.actionanand.ar.dropboxsync.BiometricResetAuthentication
import com.actionanand.ar.dropboxsync.BiometricResetPolicy
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager

suspend fun recoverManualPassword(
    manager: ManualBackupPasswordManager,
    activity: Activity,
    policy: BiometricResetPolicy,
    host: BackupAuthorization,
    verifyLabel: String,
    cancelLabel: String,
    readConfirmedPassword: suspend () -> Pair<CharArray, CharArray>?,
    showAuthOutcome: (BiometricResetAuthentication) -> Unit,
    showResetOutcome: (AuthorizedBackupPasswordResult) -> Unit,
) {
    when (val result = manager.authenticateBiometricReset(activity, policy, host, verifyLabel, cancelLabel)) {
        is BiometricResetAuthentication.Verified -> result.authorization.use { proof ->
            val (password, confirmation) = readConfirmedPassword() ?: return
            try {
                showResetOutcome(manager.resetPasswordWithBiometrics(password, confirmation, true, proof))
            } finally {
                password.fill('\u0000')
                confirmation.fill('\u0000')
            }
        }
        else -> showAuthOutcome(result)
    }
}
```

For a Dropbox reset, load `reviewPasswordReset()`, present the exact account and files to the user, then call `authenticateBiometricReset` with that review. Submit that same review with the native grant through `confirmPasswordResetWithBiometrics` or `startPasswordResetWithBiometrics` after explicit destructive confirmation. Re-review if the account, cloud files or authorization changed. The library consumes the proof when it commits the durable reset journal. An interrupted accepted reset remains recoverable through the existing resume flow. A completed remote commit or conditional deletion cannot be undone by revoking a local host token.

Manual reset changes the credential for future manual backups and never changes Dropbox credentials. Existing portable files still use their original passwords. Existing current-password change and forgotten-password recovery remain available. The policy adds a recovery route and does not enforce mandatory biometrics. Do not accept JavaScript Booleans or request IDs as evidence of native biometric verification.
