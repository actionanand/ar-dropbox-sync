package com.actionanand.ar.dropboxsync.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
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
    minimumPasswordLength: Int? = null,
) {
    var current by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    val valid = (!oldPassword || current.isNotEmpty()) && value.isNotEmpty() &&
        (!confirmPassword || (value.length >= (minimumPasswordLength ?: 1) && value == repeated))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(R.string.ar_dropbox_recovery))
                if (confirmPassword) Text(if (minimumPasswordLength == null) label(R.string.ar_dropbox_password_rule)
                    else label(R.string.ar_dropbox_password_minimum).format(minimumPasswordLength))
                if (oldPassword) PasswordField(current, { current = it }, label(R.string.ar_dropbox_old_password), label)
                PasswordField(value, { value = it }, label(R.string.ar_dropbox_password), label)
                if (confirmPassword) PasswordField(repeated, { repeated = it }, label(R.string.ar_dropbox_confirmation), label)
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
private fun PasswordField(value: String, onChange: (String) -> Unit, title: String,
    label: @Composable (Int) -> String) {
    // Deliberately transient: never save visibility or password text in saved instance state.
    var visible by remember { mutableStateOf(false) }
    val description = label(if (visible) R.string.ar_dropbox_hide_password else R.string.ar_dropbox_show_password)
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    OutlinedTextField(value, onChange, label = { Text(title) }, modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, modifier = Modifier.semantics { contentDescription = description }) {
                Canvas(Modifier.size(24.dp)) {
                    val w = size.width
                    val h = size.height
                    val eye = Path().apply {
                        moveTo(w * .08f, h * .5f)
                        quadraticBezierTo(w * .5f, -h * .12f, w * .92f, h * .5f)
                        quadraticBezierTo(w * .5f, h * 1.12f, w * .08f, h * .5f)
                        close()
                    }
                    drawPath(eye, color, style = Stroke(width = 2.dp.toPx()))
                    drawCircle(color, radius = w * .14f, center = center)
                    if (!visible) drawLine(color, Offset(w * .12f, h * .12f), Offset(w * .88f, h * .88f), 2.dp.toPx())
                }
            }
        },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
        ))
}
