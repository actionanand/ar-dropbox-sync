package com.actionanand.ar.dropboxsync.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectableGroup
import java.time.temporal.WeekFields
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import java.time.format.DateTimeFormatter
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
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DropboxScheduleDialog(
    initial: BackupSchedule,
    onDismiss: () -> Unit,
    onSave: (BackupSchedule) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    var frequency by remember(initial) { mutableStateOf(initial.frequency) }
    var time by remember(initial) { mutableStateOf(initial.time) }
    var day by remember(initial) { mutableStateOf(initial.weekday) }
    var network by remember(initial) { mutableStateOf(initial.network) }
    var pickingTime by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val timed = frequency == BackupFrequency.DAILY || frequency == BackupFrequency.WEEKLY
    if (pickingTime) {
        val picker = rememberTimePickerState(initialHour = time.hour, initialMinute = time.minute, is24Hour = false)
        AlertDialog(onDismissRequest = { pickingTime = false },
            title = { Text(label(R.string.ar_dropbox_time)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                TimeInput(state = picker)
            } },
            confirmButton = { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton({ pickingTime = false }) { Text(label(R.string.ar_dropbox_cancel)) }
                TextButton({ time = LocalTime.of(picker.hour, picker.minute); pickingTime = false }) { Text(label(R.string.ar_dropbox_save)) }
            } })
    } else AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_schedule)) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Choice(label(R.string.ar_dropbox_backup_mode), frequency, BackupFrequency.entries, { frequency = it }) { label(it.resource()) }
                if (timed) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label(R.string.ar_dropbox_time), style = MaterialTheme.typography.labelLarge)
                        OutlinedButton({ pickingTime = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(time.format(DateTimeFormatter.ofPattern("h:mm a", locale)))
                        }
                    }
                }
                if (frequency == BackupFrequency.WEEKLY) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label(R.string.ar_dropbox_weekday), style = MaterialTheme.typography.labelLarge)
                        WeekdaySelector(day, locale, true, label) { day = it }
                    }
                }
                Choice(label(R.string.ar_dropbox_network), network, BackupNetwork.entries, { network = it }) {
                    label(when (it) {
                        BackupNetwork.CONNECTED -> R.string.ar_dropbox_connected
                        BackupNetwork.UNMETERED -> R.string.ar_dropbox_unmetered
                        BackupNetwork.WIFI -> R.string.ar_dropbox_wifi
                    })
                }
            }
        },
        confirmButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) }
                TextButton({ onSave(BackupSchedule(frequency, time, day, network)) }) { Text(label(R.string.ar_dropbox_save)) }
            }
        },
    )
}

/** Compact, locale-ordered weekday chips. Selection follows the host Material theme. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WeekdaySelector(selected: DayOfWeek, locale: Locale, enabled: Boolean,
    label: @Composable (Int) -> String, onSelect: (DayOfWeek) -> Unit) {
    val first = WeekFields.of(locale).firstDayOfWeek
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        (0L until 7L).map { first.plus(it) }.forEach { day ->
            val name = label(day.resource(short = false))
            FilterChip(
                selected = day == selected,
                enabled = enabled,
                onClick = { onSelect(day) },
                label = { Text(label(day.resource(short = true))) },
                modifier = Modifier.semantics { contentDescription = name },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
    }
}

@Composable
private fun <T> Choice(title: String, value: T, choices: List<T>, onChange: (T) -> Unit, label: @Composable (T) -> String) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton({ expanded = true }, modifier = Modifier.fillMaxWidth()) {
                Text(label(value), modifier = Modifier.weight(1f))
                Text("▾")
            }
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { option -> DropdownMenuItem(text = { Text(label(option)) }, onClick = { expanded = false; onChange(option) }) }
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
                    else String.format(LocalConfiguration.current.locales[0] ?: Locale.getDefault(),
                        label(R.string.ar_dropbox_password_minimum), minimumPasswordLength))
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

internal fun DayOfWeek.resource(short: Boolean): Int = when (this) {
    DayOfWeek.SUNDAY -> if (short) R.string.ar_dropbox_day_sunday_short else R.string.ar_dropbox_day_sunday
    DayOfWeek.MONDAY -> if (short) R.string.ar_dropbox_day_monday_short else R.string.ar_dropbox_day_monday
    DayOfWeek.TUESDAY -> if (short) R.string.ar_dropbox_day_tuesday_short else R.string.ar_dropbox_day_tuesday
    DayOfWeek.WEDNESDAY -> if (short) R.string.ar_dropbox_day_wednesday_short else R.string.ar_dropbox_day_wednesday
    DayOfWeek.THURSDAY -> if (short) R.string.ar_dropbox_day_thursday_short else R.string.ar_dropbox_day_thursday
    DayOfWeek.FRIDAY -> if (short) R.string.ar_dropbox_day_friday_short else R.string.ar_dropbox_day_friday
    DayOfWeek.SATURDAY -> if (short) R.string.ar_dropbox_day_saturday_short else R.string.ar_dropbox_day_saturday
}
