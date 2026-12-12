package com.actionanand.ar.dropboxsync.sample

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.compose.DropboxPasswordDialog
import com.actionanand.ar.dropboxsync.compose.DropboxScheduleDialog
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel
import com.actionanand.ar.dropboxsync.compose.R as SyncR
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Use Compose semantics, not platform accessibility projections or screen-coordinate field order.
 * The separate device test still exercises the actual IME and screen bounds. */
@RunWith(AndroidJUnit4::class)
class DropboxDialogsComposeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val policy = PasswordPolicy(8, 18, requireUppercase = true, requireLowercase = true,
        requireNumber = true, requireSpecialCharacter = true, rejectWeakPasswords = true)
    private val passwordTag = "ar-dropbox-password"
    private val confirmationTag = "ar-dropbox-confirm-password"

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
                    DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                        label = { labels.getString(it) })
                } } }
                val setup = labels.getString(SyncR.string.ar_dropbox_set_password)
                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodes(hasText(setup) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                val scheduleSettings = labels.getString(SyncR.string.ar_dropbox_schedule_settings)
                compose.onNodeWithText(scheduleSettings).performScrollTo().assertIsNotEnabled()
                compose.onNodeWithText(setup).performScrollTo().performClick()
                awaitNode(hasTestTag(passwordTag))
                kotlinx.coroutines.delay(1100)
                val old = "123456".toCharArray()
                try {
                    remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Encrypted copy")), old, Long.MAX_VALUE))
                } finally { old.fill('\u0000') }
                edit(passwordTag, "Ta9!kX3z")
                edit(confirmationTag, "Ta9!kX3z")
                save(labels).assertIsEnabled().performClick()
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_unlock_password)))
                compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").assertDoesNotExist()
                compose.onNodeWithTag(confirmationTag).assertDoesNotExist()
                edit(passwordTag, "123456")
                save(labels).assertIsEnabled().performClick()
                compose.waitUntil(timeoutMillis = 20_000) {
                    sync.state.value.password == PasswordStatus.READY && !sync.state.value.busy
                }
                compose.onNodeWithText(scheduleSettings).performScrollTo().assertIsEnabled()
                assertEquals(listOf("Local copy"), notes.snapshot())
                assertEquals(2, remote.list().size)
            } finally { sync.disconnect() }
        }
    }

    @Test fun passwordRulesAreReactiveAndUnlockAcceptsAnOldPassword() {
        val labels = instrumentation.targetContext.localized("en")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = true)
            save(labels).assertIsNotEnabled()
            assertRule(PasswordRule.UPPERCASE, false, labels)
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            assertRule(PasswordRule.WEAK_PASSWORD, false, labels)
            edit(passwordTag, "T")
            assertRule(PasswordRule.MAXIMUM_LENGTH, true, labels)
            edit(passwordTag, "")
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            edit(passwordTag, "Ta9!kX3z")
            edit(confirmationTag, "Ta9!kX3y")
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_password_mismatch),
                useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            save(labels).assertIsNotEnabled()
            edit(confirmationTag, "Ta9!kX3z")
            save(labels).assertIsEnabled()
            assertRule(PasswordRule.UPPERCASE, true, labels)
            assertRule(PasswordRule.MAXIMUM_LENGTH, true, labels)
            compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").performScrollTo().assertIsDisplayed()
            screenshot("password-rules-en")
            compose.onNodeWithTag("$passwordTag-visibility", useUnmergedTree = true)
                .performScrollTo().assertContentDescriptionEquals(labels.getString(SyncR.string.ar_dropbox_show_password))
                .performClick()
            compose.onNodeWithTag("$passwordTag-visibility", useUnmergedTree = true)
                .assertContentDescriptionEquals(labels.getString(SyncR.string.ar_dropbox_hide_password))
            edit(passwordTag, "ta9!kx3z")
            edit(confirmationTag, "ta9!kx3z")
            save(labels).assertIsNotEnabled()
            assertRule(PasswordRule.UPPERCASE, false, labels)
            edit(passwordTag, "Ta9!kX3zR5^uPq7HNdZ")
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            val count = labels.getString(SyncR.string.ar_dropbox_password_count, 19, 18)
            compose.onNodeWithText(count, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            save(labels).assertIsNotEnabled()
        }
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = false)
            compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").assertDoesNotExist()
            edit(passwordTag, "123456")
            save(labels).assertIsEnabled()
        }
    }

    @Test fun localizedPasswordRulesRenderInLightAndDarkThemes() {
        for ((locale, dark) in listOf("en" to false, "ta" to false, "sa" to true)) {
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                showPassword(scenario, locale, create = true, dark = dark, fontScale = 1.35f)
                val labels = instrumentation.targetContext.localized(locale)
                val rule = String.format(Locale.forLanguageTag(locale),
                    labels.getString(SyncR.string.ar_dropbox_password_minimum), 8)
                compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH")
                    .performScrollTo().assertIsDisplayed().assertTextContains(rule)
                assertRule(PasswordRule.MINIMUM_LENGTH, false, labels)
                screenshot("password-rules-$locale")
            }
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
            val network = compose.onNodeWithTag("ar-dropbox-network")
            network.performScrollTo().performClick()
            val selected = compose.onNodeWithTag("ar-dropbox-network-option-${BackupNetwork.CONNECTED.ordinal}")
            val target = compose.onNodeWithTag("ar-dropbox-network-option-${BackupNetwork.WIFI.ordinal}")
            selected.assertIsDisplayed().assertTextContains(connected).assertIsSelected()
            target.assertIsDisplayed().assertTextContains(wifi).assertIsNotSelected()
            screenshot("schedule-network-en-dark")
            target.performClick()
            network.assertTextContains(wifi)
            network.performClick()
            target.assertIsSelected()
            selected.assertIsNotSelected()
            target.performClick()
            save(labels).performClick()
            assertEquals(BackupNetwork.WIFI, saved.get()?.network)
        }
    }

    private fun showPassword(scenario: ActivityScenario<NotesActivity>, tag: String, create: Boolean,
        dark: Boolean = false, fontScale: Float = 1f) {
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
        awaitNode(hasTestTag(passwordTag))
    }

    private fun Context.localized(tag: String): Context =
        createConfigurationContext(Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })

    private fun save(labels: Context) = compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_save))

    private fun edit(tag: String, input: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(input)
    }

    private fun assertRule(rule: PasswordRule, satisfied: Boolean, labels: Context) {
        val status = labels.getString(if (satisfied) SyncR.string.ar_dropbox_password_rule_met
            else SyncR.string.ar_dropbox_password_rule_unmet)
        compose.onNodeWithTag("ar-dropbox-rule-${rule.name}")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status))
    }

    private fun awaitNode(matcher: SemanticsMatcher) {
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val directory = requireNotNull(instrumentation.targetContext.getExternalFilesDir("screenshots"))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }
}
