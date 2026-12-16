package com.actionanand.ar.dropboxsync.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotesActivity : ComponentActivity() {
    private val app get() = application as NotesApplication

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { app.sync.finishAuthorization() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { NotesScreen(app) }
            }
        }
    }

    @Composable
    private fun NotesScreen(app: NotesApplication) {
        val notes by app.notes.notes.collectAsStateWithLifecycle()
        var draft by remember { mutableStateOf("") }
        var custom by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Notes", style = MaterialTheme.typography.headlineLarge)
            Text(if (app.demo == null) "Live Dropbox connection" else "Demonstration. Backups stay on this device.")
            OutlinedTextField(draft, { if (it.length <= 240) draft = it },
                label = { Text("New note") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button({
                val note = draft.trim()
                draft = ""
                scope.launch(Dispatchers.IO) { app.notes.add(note) }
            }, enabled = draft.isNotBlank() && notes.size < 200) { Text("Add note") }
            notes.forEach { Text(it) }
            if (app.demo != null) {
                TextButton({ scope.launch(Dispatchers.IO) { app.notes.clear() } }, enabled = notes.isNotEmpty()) {
                    Text("Clear sample notes")
                }
                TextButton({
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            app.demo?.simulateRemoteChange(app.notes.encode(listOf("Note from another demo device")))
                        }
                        app.sync.checkForChanges()
                    }
                }) { Text("Simulate a remote change") }
            }
            HorizontalDivider()
            TextButton({ custom = !custom }) { Text(if (custom) "Use reusable Compose UI" else "Use custom UI") }
            if (custom) CustomSync(app.sync) else DropboxSyncPanel(app.sync, this@NotesActivity)
            HorizontalDivider()
            ManualNotesBackups(app.notes, app.manual)
        }
    }

    @Composable
    private fun CustomSync(sync: DropboxSync<*>) {
        val state by sync.state.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()
        Text("Host-rendered connection and sync")
        Text(state.connection.accountName ?: "Disconnected")
        if (state.connection.status == ConnectionStatus.VERIFIED) {
            Button({ scope.launch { sync.syncNow() } }, enabled = !state.busy && state.enabled) { Text("Sync notes") }
            TextButton({ scope.launch { sync.listBackups() } }, enabled = !state.busy && state.enabled) { Text("Refresh backups") }
            Text("${state.backups.size} backups")
        } else {
            Button({ scope.launch { sync.connect(this@NotesActivity) } }, enabled = !state.busy && state.enabled) { Text("Connect") }
        }
        state.diagnostic?.let { Text(it.error.name) }
    }
}
