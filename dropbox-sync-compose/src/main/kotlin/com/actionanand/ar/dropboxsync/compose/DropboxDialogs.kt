package com.actionanand.ar.dropboxsync.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.actionanand.ar.dropboxsync.*
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun DropboxScheduleDialog(
    initial: BackupSchedule,
    onDismiss: () -> Unit,
    onSave: (BackupSchedule) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    var frequency by remember(initial) { mutableStateOf(initial.frequency) }
    var time by remember(initial) { mutableStateOf(initial.time.toString()) }
    var day by remember(initial) { mutableStateOf(initial.weekday) }
    var network by remember(initial) { mutableStateOf(initial.network) }
    val parsed = runCatching { LocalTime.parse(time) }.getOrNull()
    val timed = frequency == BackupFrequency.DAILY || frequency == BackupFrequency.WEEKLY
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_schedule)) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                Choice(frequency, BackupFrequency.entries, { frequency = it }) { label(it.resource()) }
                if (timed) {
                    OutlinedTextField(time, { time = it }, label = { Text(label(R.string.ar_dropbox_time)) },
                        singleLine = true, isError = parsed == null)
                }
                if (frequency == BackupFrequency.WEEKLY) {
                    Text(label(R.string.ar_dropbox_weekday))
                    Choice(day, DayOfWeek.entries, { day = it }) { it.getDisplayName(TextStyle.FULL, Locale.getDefault()) }
                }
                Text(label(R.string.ar_dropbox_network))
                Choice(network, BackupNetwork.entries, { network = it }) {
                    label(when (it) {
                        BackupNetwork.CONNECTED -> R.string.ar_dropbox_connected
                        BackupNetwork.UNMETERED -> R.string.ar_dropbox_unmetered
                        BackupNetwork.WIFI -> R.string.ar_dropbox_wifi
                    })
                }
            }
        },
        confirmButton = {
            TextButton({ onSave(BackupSchedule(frequency, parsed ?: initial.time, day, network)) },
                enabled = !timed || parsed != null) { Text(label(R.string.ar_dropbox_save)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
    )
}

@Composable
private fun <T> Choice(value: T, choices: List<T>, onChange: (T) -> Unit, label: @Composable (T) -> String) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }) { Text(label(value)) }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { option ->
                DropdownMenuItem(text = { Text(label(option)) }, onClick = { expanded = false; onChange(option) })
            }
        }
    }
}

/** The caller owns and clears the submitted character arrays. Text is kept in transient dialog state. */
@Composable
fun DropboxPasswordDialog(
    title: String,
    confirmPassword: Boolean,
    oldPassword: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (CharArray, CharArray, CharArray) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    var current by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    val valid = (!oldPassword || current.isNotBlank()) && value.isNotBlank() &&
        (!confirmPassword || (value.length >= 12 && value == repeated))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(R.string.ar_dropbox_recovery))
                if (confirmPassword) Text(label(R.string.ar_dropbox_password_rule))
                if (oldPassword) PasswordField(current, { current = it }, label(R.string.ar_dropbox_old_password))
                PasswordField(value, { value = it }, label(R.string.ar_dropbox_password))
                if (confirmPassword) PasswordField(repeated, { repeated = it }, label(R.string.ar_dropbox_confirmation))
            }
        },
        confirmButton = {
            TextButton({
                val old = current.toCharArray()
                val next = value.toCharArray()
                val confirmation = repeated.toCharArray()
                current = ""; value = ""; repeated = ""
                onSubmit(old, next, confirmation)
            }, enabled = valid) { Text(label(R.string.ar_dropbox_save)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
    )
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, title: String) {
    OutlinedTextField(value, { if (it.length <= 256) onChange(it) }, label = { Text(title) },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
        ))
}
