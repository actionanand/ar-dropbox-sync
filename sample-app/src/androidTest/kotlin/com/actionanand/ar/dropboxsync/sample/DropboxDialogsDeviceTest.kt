package com.actionanand.ar.dropboxsync.sample

import android.content.res.Configuration
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.BackupNetwork
import com.actionanand.ar.dropboxsync.BackupSchedule
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.DropboxSyncConfig
import com.actionanand.ar.dropboxsync.PasswordPolicy
import com.actionanand.ar.dropboxsync.SyncError
import com.actionanand.ar.dropboxsync.SyncResult
import com.actionanand.ar.dropboxsync.compose.DropboxPasswordDialog
import com.actionanand.ar.dropboxsync.compose.DropboxScheduleDialog
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.compose.R as SyncR
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DropboxDialogsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui get() = instrumentation.uiAutomation
    private val policy = PasswordPolicy(8, 18, requireUppercase = true, requireLowercase = true,
        requireNumber = true, requireSpecialCharacter = true, rejectWeakPasswords = true)

    @Test fun openSetupTransitionsToUnlockWhenTheLatestBackupBecomesEncrypted() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val id = "setup-race-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Setup race", storageNamespace = id, managedDirectory = "/sample-notes",
                passwordProtectionEnabled = true), notes, policy, demonstrationRemote = remote)
        notes.add("Local copy")
        remote.simulateRemoteChange(notes.encode(listOf("Earlier plaintext")))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            try {
                val labels = context.localized("en")
                scenario.onActivity { activity.setContent { MaterialTheme {
                    DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()), label = { labels.getString(it) })
                } } }
                assertTrue(panelAction("Set backup password", toEnd = false).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                text("Cancel")
                kotlinx.coroutines.delay(1100)
                val old = "123456".toCharArray()
                try {
                    remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Encrypted copy")), old, Long.MAX_VALUE))
                } finally { old.fill('\u0000') }
                scroll(toEnd = true)
                edit(0, "Ta9!kX3z")
                edit(1, "Ta9!kX3z")
                assertTrue(panelAction("Save", toEnd = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                text("Unlock encrypted backup")
                assertNull(textOnce("At least 8 characters."))
                edit(0, "123456")
                assertTrue(panelAction("Save", toEnd = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await { true.takeIf { sync.state.value.password == com.actionanand.ar.dropboxsync.PasswordStatus.READY } }
                assertEquals(listOf("Local copy"), notes.snapshot())
                assertEquals(2, remote.list().size)
            } finally { sync.disconnect() }
        }
    }

    @Test fun manualSyncPromptsOnceAfterSetupIsDismissed() = runBlocking {
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        val context = instrumentation.targetContext.applicationContext
        val id = "setup-dismissible-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Setup gate", storageNamespace = id, managedDirectory = "/sample-notes",
                passwordProtectionEnabled = true), notes, policy, demonstrationRemote = remote)
        notes.add("Never upload this as plaintext")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            try {
                val labels = context.localized("en")
                scenario.onActivity {
                    activity.setContent { MaterialTheme {
                        val density = LocalDensity.current.density
                        CompositionLocalProvider(LocalDensity provides Density(density * 0.75f)) {
                            DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                                label = { labels.getString(it) })
                        }
                    } }
                }
                instrumentation.waitForIdleSync()
                text("Backup password required")
                assertTrue(panelAction("Sync now", toEnd = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue(clickable(text("Cancel")).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await { true.takeIf { textOnce("Cancel") == null } }
                hideKeyboard()
                assertTrue(panelAction("Sync now", toEnd = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await { true.takeIf { sync.state.value.diagnostic?.error == SyncError.SETUP_REQUIRED && !sync.state.value.busy } }
                assertNull(textOnce("Cancel"))
                assertTrue(remote.list().isEmpty())
                assertTrue(panelAction("Set backup password", toEnd = false).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await {
                    hideKeyboard()
                    textOnce("Cancel")
                }
                Unit
            } finally { sync.disconnect() }
        }
    }

    @Test fun passwordRulesAreReactiveAndUnlockAcceptsAnOldPassword() {
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = true)
            assertFalse(clickable(text("Save")).isEnabled)
            scroll(toEnd = true)
            edit(0, "Ta9!kX3z")
            edit(1, "Ta9!kX3y")
            scroll(toEnd = true)
            text("Passwords do not match.")
            assertFalse(clickable(text("Save")).isEnabled)
            edit(1, "Ta9!kX3z")
            await { clickable(textOnce("Save") ?: return@await null).takeIf { it.isEnabled } }
            scroll(toEnd = false)
            screenshot("password-rules-en")
            scroll(toEnd = true)
            val visible = await { nodes().firstOrNull { it.contentDescription == "Show password" } }
            assertTrue(visible.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await { nodes().firstOrNull { it.contentDescription == "Hide password" } }
            edit(0, "ta9!kx3z")
            edit(1, "ta9!kx3z")
            assertFalse(clickable(text("Save")).isEnabled)
            edit(0, "Ta9!kX3zR5^uPq7HNdZ")
            scroll(toEnd = false)
            text("19 of 18 characters")
            assertFalse(clickable(text("Save")).isEnabled)
        }
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = false)
            assertNull(textOnce("At least 8 characters."))
            edit(0, "123456")
            await { clickable(textOnce("Save") ?: return@await null).takeIf { it.isEnabled } }
        }
    }

    @Test fun localizedPasswordRulesRenderInLightAndDarkThemes() {
        for ((locale, dark) in listOf("en" to false, "ta" to false, "sa" to true)) {
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                showPassword(scenario, locale, create = true, dark = dark, fontScale = 1.35f)
                val context = instrumentation.targetContext.localized(locale)
                val rule = String.format(Locale.forLanguageTag(locale), context.getString(SyncR.string.ar_dropbox_password_minimum), 8)
                await {
                    hideKeyboard()
                    scroll(toEnd = false)
                    textOnce(rule)
                }
                screenshot("password-rules-$locale")
            }
        }
    }

    @Test fun focusedPasswordFieldAndActionsStayAboveTheKeyboard() {
        val labels = instrumentation.targetContext.localized("sa")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "sa", create = true, dark = true, fontScale = 1.35f)
            scroll(toEnd = true)
            val field = await { nodes().firstOrNull { it.className == "android.widget.EditText" } }
            val fieldHeight = Rect().apply(field::getBoundsInScreen).height()
            assertTrue(clickable(field).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val keyboardTop = await { ui.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
                .let { window -> Rect().apply(window::getBoundsInScreen).top }
            await {
                val focused = nodes().firstOrNull { it.className == "android.widget.EditText" && it.isFocused }
                val save = textOnce(labels.getString(SyncR.string.ar_dropbox_save))
                val cancel = textOnce(labels.getString(SyncR.string.ar_dropbox_cancel))
                val controls = listOfNotNull(focused, save, cancel)
                true.takeIf { focused != null && Rect().apply(focused::getBoundsInScreen).height() >= fieldHeight &&
                    controls.size == 3 && controls.all {
                    val bounds = Rect().apply(it::getBoundsInScreen)
                    bounds.height() > 0 && bounds.bottom <= keyboardTop
                } }
            }
            screenshot("password-keyboard-sa-dark")
        }
    }

    @Test fun scheduleMenuShowsSelectionAndSavesTheNewNetwork() {
        val saved = AtomicReference<BackupSchedule>()
        val labels = instrumentation.targetContext.localized("en")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        DropboxScheduleDialog(BackupSchedule(), {}, saved::set, label = { labels.getString(it) })
                    }
                }
            }
            val connected = labels.getString(SyncR.string.ar_dropbox_connected)
            val wifi = labels.getString(SyncR.string.ar_dropbox_wifi)
            assertTrue(clickable(text(connected)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            text(wifi)
            screenshot("schedule-network-en-dark")
            if (Build.VERSION.SDK_INT >= 30) {
                await { nodes().firstOrNull { node -> node.text?.toString() == connected &&
                    generateSequence(node) { it.parent }.any { it.isSelected } } }
            }
            assertTrue(clickable(text(wifi)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            text(wifi)
            assertTrue(clickable(text(labels.getString(SyncR.string.ar_dropbox_save))).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertEquals(BackupNetwork.WIFI, await { saved.get() }.network)
        }
    }

    private fun showPassword(scenario: ActivityScenario<NotesActivity>, tag: String, create: Boolean,
        dark: Boolean = false, fontScale: Float = 1f) {
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        scenario.onActivity { activity ->
            val localized = activity.localized(tag)
            activity.setContent {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalConfiguration provides localized.resources.configuration,
                    LocalDensity provides Density(density, fontScale)) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        val title = if (create) SyncR.string.ar_dropbox_set_password else SyncR.string.ar_dropbox_unlock_password
                        DropboxPasswordDialog(localized.getString(title), create, false, {},
                            { old, password, confirmation -> listOf(old, password, confirmation).forEach { it.fill('\u0000') } },
                            policy, label = { localized.getString(it) })
                    }
                }
            }
        }
        text(instrumentation.targetContext.localized(tag).getString(SyncR.string.ar_dropbox_save))
        hideKeyboard()
        scroll(toEnd = false)
    }

    private fun android.content.Context.localized(tag: String): android.content.Context =
        createConfigurationContext(Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })

    private fun edit(index: Int, input: String) {
        val field = await { nodes().filter { it.className == "android.widget.EditText" }
            .sortedBy { Rect().apply(it::getBoundsInScreen).top }.getOrNull(index) }
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, input) }
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        instrumentation.waitForIdleSync()
        hideKeyboard()
    }

    private fun hideKeyboard() {
        repeat(3) {
            if (ui.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
                ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                instrumentation.waitForIdleSync()
            }
            SystemClock.sleep(100)
        }
    }

    private fun scroll(toEnd: Boolean) {
        val action = if (toEnd) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        repeat(4) {
            val viewport = nodes().firstOrNull { it.isScrollable && it.actions and action != 0 } ?: return
            if (!viewport.performAction(action)) return
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
        }
    }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo =
        generateSequence(node) { it.parent }.first { it.isClickable }

    private fun panelAction(value: String, toEnd: Boolean): AccessibilityNodeInfo {
        var forward = toEnd
        return await {
            textOnce(value)?.let(::clickable)?.takeIf { it.isEnabled } ?: run {
                val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                val viewport = nodes().firstOrNull { it.isScrollable && it.actions and action != 0 }
                if (viewport?.performAction(action) != true) forward = !forward
                null
            }
        }
    }

    private fun text(value: String) = await { textOnce(value) }
    private fun textOnce(value: String) = nodes().firstOrNull { it.text?.toString() == value }

    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            add(node)
            repeat(node.childCount) { node.getChild(it)?.let(::visit) }
        }
        ui.rootInActiveWindow?.let(::visit)
    }

    private fun <T : Any> await(find: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(100)
        }
        error("The expected dialog element or state did not appear")
    }

    private fun screenshot(name: String) {
        val directory = requireNotNull(instrumentation.targetContext.getExternalFilesDir("screenshots"))
        val bitmap = checkNotNull(ui.takeScreenshot())
        try { File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }
}
