package com.actionanand.ar.dropboxsync.compose

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.actionanand.ar.dropboxsync.BiometricResetAuthentication
import com.actionanand.ar.dropboxsync.BiometricResetAvailability
import com.actionanand.ar.dropboxsync.BiometricResetPolicy

@Composable
internal fun BiometricResetAction(availability: BiometricResetAvailability, onClick: () -> Unit, label: @Composable (Int) -> String) {
    if (availability == BiometricResetAvailability.HIDDEN) return
    val reason = when (availability) {
        BiometricResetAvailability.DISABLED -> label(R.string.ar_biometric_disabled)
        BiometricResetAvailability.UNAVAILABLE -> label(R.string.ar_biometric_unavailable)
        else -> null
    }
    TextButton(onClick, enabled = availability == BiometricResetAvailability.AVAILABLE,
        modifier = Modifier.semantics { if (reason != null) stateDescription = reason }) {
        Icon(Icons.Filled.Fingerprint, contentDescription = null)
        Text(label(R.string.ar_biometric_reset))
    }
    if (reason != null) Text(reason)
}

internal fun BiometricResetAuthentication.message() = when (this) {
    is BiometricResetAuthentication.Verified -> null
    BiometricResetAuthentication.Cancelled -> R.string.ar_biometric_cancelled
    is BiometricResetAuthentication.Unavailable -> R.string.ar_biometric_unavailable
    is BiometricResetAuthentication.Failed -> R.string.ar_biometric_failed
}

@Composable
internal fun resetAvailability(policy: BiometricResetPolicy, ready: Boolean,
    checkAvailability: () -> BiometricResetAvailability,
): BiometricResetAvailability {
    val enabled by policy.enabled.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumeCount by remember(lifecycle) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumeCount++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Read the epoch to refresh device enrollment after returning from Android settings.
    val availability = key(resumeCount) { checkAvailability() }
    return when {
        availability == BiometricResetAvailability.HIDDEN -> availability
        !enabled -> BiometricResetAvailability.DISABLED
        availability == BiometricResetAvailability.AVAILABLE && !ready -> BiometricResetAvailability.BUSY
        else -> availability
    }
}
