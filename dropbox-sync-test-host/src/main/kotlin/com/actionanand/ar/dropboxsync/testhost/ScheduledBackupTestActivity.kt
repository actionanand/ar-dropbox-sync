package com.actionanand.ar.dropboxsync.testhost

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel

class ScheduledBackupTestActivity : ComponentActivity() {
    fun showPanel(sync: DropboxSync<*>) {
        setContent {
            MaterialTheme {
                DropboxSyncPanel(sync, this, Modifier.verticalScroll(rememberScrollState()),
                    label = { getString(it) })
            }
        }
    }
}
