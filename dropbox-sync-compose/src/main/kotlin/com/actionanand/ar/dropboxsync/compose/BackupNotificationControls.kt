package com.actionanand.ar.dropboxsync.compose

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.actionanand.ar.dropboxsync.BackupOperationOptions
import java.util.concurrent.atomic.AtomicBoolean

private const val BACKUP_CHANNEL = BackupOperationOptions.NOTIFICATION_CHANNEL_ID
private val permissionRequestInFlight = AtomicBoolean()

@Composable
internal fun BackupNotificationControls(activity: Activity, options: BackupOperationOptions,
    label: @Composable (Int) -> String) {
    if (!options.manageNotificationPermission || LocalActivityResultRegistryOwner.current == null) return

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences = remember(activity) { activity.getSharedPreferences("ar-notification-ui", Context.MODE_PRIVATE) }
    var asked by remember { mutableStateOf(preferences.getBoolean("requested", false)) }
    var explain by rememberSaveable { mutableStateOf(false) }
    var granted by remember { mutableStateOf(activity.hasNotificationPermission()) }
    val manager = activity.getSystemService(NotificationManager::class.java)
    fun notificationsEnabled() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(BACKUP_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    var available by remember { mutableStateOf(notificationsEnabled()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionRequestInFlight.set(false)
        granted = activity.hasNotificationPermission()
        available = notificationsEnabled()
    }
    DisposableEffect(lifecycle, activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = activity.hasNotificationPermission()
                available = notificationsEnabled()
                if (granted) explain = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val canRequest = Build.VERSION.SDK_INT >= 33 && !granted &&
        (!asked || activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
    if (canRequest) {
        TextButton(onClick = {
            // Read the actual permission again in case another feature just obtained it.
            granted = activity.hasNotificationPermission()
            if (!granted && !permissionRequestInFlight.get() && lifecycle.currentState == Lifecycle.State.RESUMED) explain = true
        }) { Text(label(R.string.ar_dropbox_notification_enable)) }
    } else if (!granted || !available) {
        TextButton(onClick = {
            val channelDisabled = manager.getNotificationChannel(BACKUP_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
            val intent = Intent(if (channelDisabled && activity.hasNotificationPermission() && manager.areNotificationsEnabled())
                Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, BACKUP_CHANNEL)
            try { activity.startActivity(intent) } catch (_: ActivityNotFoundException) { }
            catch (_: SecurityException) { }
        }) { Text(label(R.string.ar_dropbox_notification_settings)) }
    }
    if (explain && canRequest && !activity.hasNotificationPermission() && !permissionRequestInFlight.get()) {
        val appName = activity.applicationInfo.loadLabel(activity.packageManager).toString()
        AlertDialog(
            onDismissRequest = { explain = false },
            title = { Text(options.notificationPermissionTitle ?: label(R.string.ar_dropbox_notification_title).format(appName)) },
            text = { Text(options.notificationPermissionDescription ?: label(R.string.ar_dropbox_notification_description)) },
            confirmButton = {
                TextButton(onClick = {
                    explain = false
                    granted = activity.hasNotificationPermission()
                    if (!granted && lifecycle.currentState == Lifecycle.State.RESUMED && !activity.isFinishing &&
                        permissionRequestInFlight.compareAndSet(false, true)) {
                        try {
                            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            asked = true
                            preferences.edit().putBoolean("requested", true).apply()
                        } catch (_: IllegalStateException) { permissionRequestInFlight.set(false) }
                        catch (_: SecurityException) { permissionRequestInFlight.set(false) }
                    }
                }) { Text(label(R.string.ar_dropbox_notification_enable)) }
            },
            dismissButton = { TextButton(onClick = { explain = false }) { Text(label(R.string.ar_dropbox_cancel)) } },
        )
    }
}

private fun Activity.hasNotificationPermission(): Boolean = Build.VERSION.SDK_INT < 33 ||
    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
