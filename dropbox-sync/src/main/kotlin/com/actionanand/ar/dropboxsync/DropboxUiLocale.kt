package com.actionanand.ar.dropboxsync

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale

/** Resolve UI resources from the host locale. No separate user language preference. */
object DropboxUiLocale {
    fun hostLocale(context: Context): Locale =
        context.resources.configuration.locales[0] ?: Locale.getDefault()

    fun effectiveLocale(context: Context, config: DropboxSyncConfig): Locale =
        effectiveLocale(hostLocale(context), config)

    fun effectiveLocale(host: Locale, config: DropboxSyncConfig): Locale {
        val language = config.resolveLanguage(host.toLanguageTag())
        return if (DropboxLanguage.fromTag(host.toLanguageTag()) == language) host
        else Locale.forLanguageTag(language.tag)
    }

    /** Use the host's localized context, not an unconfigured application context on older Android.
     * The scoped context never changes the app locale or the global default locale.
     */
    fun localizedContext(context: Context, config: DropboxSyncConfig,
        hostConfiguration: Configuration = context.resources.configuration): Context {
        val host = hostConfiguration.locales[0] ?: Locale.getDefault()
        val locale = effectiveLocale(host, config)
        val configuration = Configuration(hostConfiguration).apply {
            setLocales(LocaleList(locale))
            setLayoutDirection(locale)
        }
        return context.createConfigurationContext(configuration)
    }
}
