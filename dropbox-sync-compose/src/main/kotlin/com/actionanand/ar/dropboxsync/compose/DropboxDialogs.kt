package com.actionanand.ar.dropboxsync.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import java.time.temporal.WeekFields
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import java.time.format.DateTimeFormatter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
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
                Choice("ar-dropbox-mode", label(R.string.ar_dropbox_backup_mode), frequency, BackupFrequency.entries, { frequency = it }) { label(it.resource()) }
                if (timed) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label(R.string.ar_dropbox_time), style = MaterialTheme.typography.labelLarge)
                        OutlinedButton({ pickingTime = true }, modifier = Modifier.fillMaxWidth().testTag("ar-dropbox-schedule-time")) {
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
                Choice("ar-dropbox-network", label(R.string.ar_dropbox_network), network, BackupNetwork.entries, { network = it }) {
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
private fun <T> Choice(tag: String, title: String, value: T, choices: List<T>, onChange: (T) -> Unit, label: @Composable (T) -> String) {
    var expanded by remember { mutableStateOf(false) }
    // Keep the options in the dialog's scrollable content. The experimental Material3
    // exposed-dropdown ABI differs between library and newer host Material3 versions.
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge)
        OutlinedButton({ expanded = !expanded }, modifier = Modifier.fillMaxWidth().testTag(tag)) {
            Text(label(value))
        }
        if (expanded) {
            choices.forEachIndexed { index, option ->
                val isSelected = option == value
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$tag-option-$index").then(
                        if (isSelected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier,
                    ).selectable(isSelected, role = Role.RadioButton, onClick = { expanded = false; onChange(option) })
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label(option))
                    if (isSelected) Icon(Icons.Default.Check, contentDescription = null)
                }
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
) = DropboxPasswordDialog(title, confirmPassword, oldPassword, onDismiss, onSubmit, PasswordPolicy(),
    legacyMinimumLength = minimumPasswordLength, label = label)

/** Shows creation rules only when a new password is being set or rotated. */
@Composable
fun DropboxPasswordDialog(
    title: String,
    confirmPassword: Boolean,
    oldPassword: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (CharArray, CharArray, CharArray) -> Unit,
    passwordPolicy: PasswordPolicy,
    legacyMinimumLength: Int? = null,
    submitting: Boolean = false,
    submissionError: String? = null,
    label: @Composable (Int) -> String = { stringResource(it) },
) = DropboxPasswordDialog(title, confirmPassword, oldPassword, onDismiss, onSubmit, passwordPolicy, emptySet(),
    legacyMinimumLength, submitting, submissionError, label)

@Composable
fun DropboxPasswordDialog(
    title: String,
    confirmPassword: Boolean,
    oldPassword: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (CharArray, CharArray, CharArray) -> Unit,
    passwordPolicy: PasswordPolicy,
    weakPasswordTerms: Set<String>,
    legacyMinimumLength: Int? = null,
    submitting: Boolean = false,
    submissionError: String? = null,
    label: @Composable (Int) -> String = { stringResource(it) },
) = DropboxPasswordDialogContent(title, confirmPassword, oldPassword, onDismiss, onSubmit,
    passwordPolicy, weakPasswordTerms, legacyMinimumLength, submitting, submissionError, label)

@Composable
internal fun DropboxPasswordDialogContent(
    title: String,
    confirmPassword: Boolean,
    oldPassword: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (CharArray, CharArray, CharArray) -> Unit,
    passwordPolicy: PasswordPolicy,
    weakPasswordTerms: Set<String>,
    legacyMinimumLength: Int? = null,
    submitting: Boolean = false,
    submissionError: String? = null,
    label: @Composable (Int) -> String,
    progress: Int = R.string.ar_dropbox_password_validating,
    onForgotPassword: (() -> Unit)? = null,
    reset: Boolean = false,
) = PasswordDialogContent(title, confirmPassword, oldPassword, onDismiss, onSubmit, passwordPolicy,
    weakPasswordTerms, legacyMinimumLength, submitting, submissionError, label, progress, onForgotPassword, reset)

@Composable
internal fun PasswordDialogContent(
    title: String,
    confirmPassword: Boolean,
    oldPassword: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (CharArray, CharArray, CharArray) -> Unit,
    passwordPolicy: PasswordPolicy,
    weakPasswordTerms: Set<String>,
    legacyMinimumLength: Int? = null,
    submitting: Boolean = false,
    submissionError: String? = null,
    label: @Composable (Int) -> String,
    progress: Int = R.string.ar_dropbox_password_validating,
    onForgotPassword: (() -> Unit)? = null,
    reset: Boolean = false,
    manualPassword: Boolean = false,
) {
    var current by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var submissionStarted by remember { mutableStateOf(false) }
    // A second input event can arrive before the caller's busy state recomposes this dialog.
    LaunchedEffect(submitting, submissionStarted) {
        if (submissionStarted && !submitting) {
            withFrameNanos { }
            submissionStarted = false
        }
    }
    val blocked = submitting || submissionStarted
    var viewportHeight by remember { mutableIntStateOf(0) }
    // Capture the host locale before entering the dialog window, whose LocalConfiguration
    // may use the device locale rather than the host-provided app language (API 35).
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val technicalPolicy = remember { PasswordPolicy() }
    val validation = remember(value, confirmPassword, passwordPolicy, legacyMinimumLength, weakPasswordTerms) {
        if (confirmPassword) passwordPolicy.validate(value, legacyMinimumLength, weakPasswordTerms) else technicalPolicy.validate(value)
    }
    val oldValid = !oldPassword || remember(current) { technicalPolicy.validate(current).isValid }
    val matches = !confirmPassword || value == repeated
    val valid = oldValid && validation.isValid && matches && !blocked
    AlertDialog(
        onDismissRequest = { if (!submitting && !submissionStarted) onDismiss() },
        modifier = Modifier.safeDrawingPadding().imePadding(),
        properties = DialogProperties(decorFitsSystemWindows = false, dismissOnBackPress = !blocked,
            dismissOnClickOutside = !blocked),
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).onSizeChanged { viewportHeight = it.height }
                .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (blocked) {
                    Row(Modifier.fillMaxWidth().testTag("ar-dropbox-password-progress"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        DropboxTwoRingLoader()
                        Text(label(progress))
                    }
                } else {
                    if (confirmPassword) {
                        if (manualPassword) Text(label(R.string.ar_manual_password_recovery))
                        else {
                            if (!oldPassword && !reset) Text(label(R.string.ar_dropbox_password_setup_reason))
                            Text(label(R.string.ar_dropbox_recovery))
                        }
                        PasswordRules(passwordPolicy, legacyMinimumLength, validation, value.isNotEmpty(), locale, label)
                    }
                    if (submissionError != null) Text(submissionError, color = MaterialTheme.colorScheme.error)
                    if (oldPassword) PasswordField("ar-dropbox-current-password", current, { current = it }, label(R.string.ar_dropbox_old_password), viewportHeight, label)
                    PasswordField("ar-dropbox-password", value, { value = it }, label(R.string.ar_dropbox_password), viewportHeight, label)
                    if (PasswordRule.INVALID_UNICODE in validation.failures || PasswordRule.TECHNICAL_LIMIT in validation.failures) {
                        Text(label(R.string.ar_dropbox_password_invalid_input), color = MaterialTheme.colorScheme.error)
                    }
                    if (confirmPassword) {
                        PasswordField("ar-dropbox-confirm-password", repeated, { repeated = it }, label(R.string.ar_dropbox_confirmation), viewportHeight, label)
                        if (repeated.isNotEmpty() && !matches) {
                            Text(label(R.string.ar_dropbox_password_mismatch), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    onForgotPassword?.let { action ->
                        TextButton(action) { Text(label(R.string.ar_dropbox_forgot_password)) }
                    }
                }
            }
        },
        confirmButton = {
            val focusManager = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            TextButton({
                if (!valid || submissionStarted || value.isEmpty()) return@TextButton
                submissionStarted = true
                val old = current.toCharArray()
                val next = value.toCharArray()
                val confirmation = repeated.toCharArray()
                focusManager.clearFocus(force = true)
                keyboard?.hide()
                current = ""; value = ""; repeated = ""
                onSubmit(old, next, confirmation)
            }, enabled = valid) { Text(label(if (reset) R.string.ar_dropbox_reset_confirm else R.string.ar_dropbox_save)) }
        },
        dismissButton = {
            TextButton({ if (!submitting && !submissionStarted) onDismiss() }, enabled = !blocked) {
                Text(label(R.string.ar_dropbox_cancel))
            }
        },
    )
}

@Composable
private fun PasswordRules(policy: PasswordPolicy, legacyMinimum: Int?, validation: PasswordValidation,
    edited: Boolean, locale: Locale, label: @Composable (Int) -> String) {
    for (rule in policy.configuredRules(legacyMinimum)) {
        val message = when (rule) {
            PasswordRule.MINIMUM_LENGTH -> String.format(locale, label(R.string.ar_dropbox_password_minimum), policy.minimumLength)
            PasswordRule.LEGACY_MINIMUM_LENGTH -> String.format(locale, label(R.string.ar_dropbox_password_legacy_minimum), legacyMinimum)
            PasswordRule.MAXIMUM_LENGTH -> String.format(locale, label(R.string.ar_dropbox_password_maximum), policy.maximumLength)
            PasswordRule.UPPERCASE -> label(R.string.ar_dropbox_password_uppercase)
            PasswordRule.LOWERCASE -> label(R.string.ar_dropbox_password_lowercase)
            PasswordRule.NUMBER -> label(R.string.ar_dropbox_password_number)
            PasswordRule.SPECIAL_CHARACTER -> label(R.string.ar_dropbox_password_special)
            PasswordRule.WEAK_PASSWORD -> label(R.string.ar_dropbox_password_uncommon)
            else -> error("Unexpected creation rule")
        }
        val satisfied = edited && rule !in validation.failures
        val status = label(if (satisfied) R.string.ar_dropbox_password_rule_met else R.string.ar_dropbox_password_rule_unmet)
        Row(Modifier.testTag("ar-dropbox-rule-${rule.name}").semantics(mergeDescendants = true) { stateDescription = status },
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(18.dp)) {
                if (satisfied) Icon(Icons.Default.Check, contentDescription = null)
            }
            Text(message, textDecoration = if (satisfied) TextDecoration.LineThrough else TextDecoration.None)
        }
    }
    policy.maximumLength?.let { maximum ->
        Text(String.format(locale, label(R.string.ar_dropbox_password_count), validation.characterCount, maximum),
            style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun PasswordField(tag: String, value: String, onChange: (String) -> Unit, title: String, viewportHeight: Int,
    label: @Composable (Int) -> String) {
    // Deliberately transient: never save visibility or password text in saved instance state.
    var visible by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val bringIntoView = remember { BringIntoViewRequester() }
    val keyboardBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboardBottom, viewportHeight) {
        if (focused) bringIntoView.bringIntoView()
    }
    val description = label(if (visible) R.string.ar_dropbox_hide_password else R.string.ar_dropbox_show_password)
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    OutlinedTextField(value, onChange, label = { Text(title) }, modifier = Modifier.fillMaxWidth()
        .bringIntoViewRequester(bringIntoView).onFocusChanged { focused = it.isFocused }.testTag(tag),
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, modifier = Modifier.testTag("$tag-visibility").semantics { contentDescription = description }) {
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
