# Localization

The optional Material 3 Compose module ships complete library-owned string resources in English (default, `values`), Tamil (`values-ta`, BCP 47 `ta`) and Sanskrit (`values-sa`, BCP 47 `sa`). Device default is a locale-selection mode, not a separate translation. The library never changes the global or host application locale. It checks only the primary host Activity/Compose locale. Supported host languages always take precedence, including regional variants. An unsupported primary language defaults to English even if a secondary system locale is Tamil or Sanskrit. A host can configure a different fallback and optionally permit users to choose a fallback. The choice is stored independently by storage namespace and used only while the host language is unsupported.

## Host configuration

Use the normal UI with no additional language configuration:

```kotlin
DropboxSyncPanel(sync = app.dropbox, activity = this)
```

### Configurable fallback

```kotlin
DropboxSyncConfig(
    appName = "Example",
    defaultLanguage = DropboxLanguage.ENGLISH,
    allowFallbackLanguageSelection = true,
)
```

The Compose panel displays a **Dropbox language** action only when the primary host language is unsupported and selection is enabled. English, தமிழ் and संस्कृतम् appear in their native names. Save applies immediately and persists across restarts; Cancel leaves the choice unchanged. Reset clears the saved override and uses the host-configured default. For a fixed fallback set `allowFallbackLanguageSelection = false`; any saved override is ignored. The selected host language still wins when supported. The fallback changes only the library UI, not app language, account, backup format or scheduling. For custom UI, use `DropboxUiLocale.effectiveLocale(context, config)`, `localizedContext(context, config)`, and `setFallback(context, config, language)` (null resets). Pass the host's localized Activity context, or its equivalent configured application context. The built-in panel provides a scoped resource context to Compose; custom label/error callbacks must honor that locale rather than capture an unlocalized context.

For Android 13+ set per-app locales with `LocaleManager.applicationLocales` (or use AndroidX AppCompat's `AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ta"))` across supported API levels). Empty locales mean follow the device. The host must expose its own supported language choices, configure its locale list in its app manifest/locale config if using system per-app language settings, and ensure the Activity/resources and Compose configuration update after a language change. For API 26–32, a host using a custom locale wrapper should apply its selected locale to the Activity context before composition and recreate the Activity when needed. Do not call `Locale.setDefault` from the library. No locale change should modify Dropbox credentials, scheduling, backup naming or contents.

A host may override a specific resource by declaring the same `ar_dropbox_*` string name in its app resources for each desired locale. Alternatively, provide a composable label resolver:

```kotlin
DropboxSyncPanel(
    sync = app.dropbox,
    activity = this,
    label = { id -> stringResource(id) },
)
```

Map selected IDs to host-owned translated resources if desired. Preserve positional format arguments such as `%1$s`, `%2$s`, `%1$d`. Use the active UI locale for formatting. Optional `errorLabel` may return a localized user-facing message for specific typed errors or null to use the library translation. Never expose enum names, exception text, secrets or internal identifiers. Custom UI using the headless library is responsible for its own messages.

## Adapter messages and other boundaries

The host adapter owns domain-specific `RestorePreview.summary`, `details` and `RestoreReport.summary` (e.g., notes, saved places or journey records). Resolve these with `DropboxUiLocale.localizedContext(hostLocalizedContext, config)`, even from an application-scoped adapter, and regenerate previews after a locale change. For a custom host label/error callback, use that same helper or Compose's scoped `stringResource`. Host text already generated in an existing preview is not automatically translated. The library does not translate arbitrary host data. Filenames, account names and backup payloads are not translated. Dropbox OAuth screens and Android/Material platform widgets use their own available translations. Date/time formatting follows the active locale, with AM/PM display; weekday full and short labels are explicitly translated so they do not depend on platform Sanskrit weekday support.

## Add another language

1. Copy `dropbox-sync-compose/src/main/res/values/strings.xml` into a new `values-<language>/strings.xml` directory (e.g., `values-hi`), using standard Android qualifiers. For regional variants use Android's supported resource qualifiers.
2. Translate every string, including the full/short weekday labels, accessibility descriptions, errors, schedule/network settings, restore and password messages. Keep identifiers and positional argument types unchanged. Use Android XML escaping; do not translate product names, placeholders or internal IDs.
3. Register the new language/tag and native display name in `DropboxLanguage` in `sync-core/BackupModels.kt`, then run `python3 scripts/validate-translations.py` and `bash gradlew lint test assembleDebug`. CI enforces complete key sets, nonempty text and matching format placeholders.
4. Test with the host selected locale on API 26–32 and 33+, device-default mode, unsupported-locale fallback, large fonts, light/dark themes, dialogs, status text, weekday chips and errors. A native-language review is recommended before publishing.
5. Add the language to the host app's language settings and packaging configuration as appropriate. If the app restricts resource configurations or uses language-split delivery, ensure the desired locale resources are retained and installed. The library does not automatically add languages to the host's language menu.

The host can contribute new locale files to the library or supply its own translations using resource overrides. No changes to backup transport, crypto or database APIs are required.
