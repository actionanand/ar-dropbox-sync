package com.actionanand.ar.dropboxsync

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale

/** UI-only preference, isolated from account credentials, backup schedules and sync journals. */
object DropboxUiLocale {
    private const val PREFERENCES = "ar_dropbox_ui_language"
    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun savedFallback(context: Context, config: DropboxSyncConfig): DropboxLanguage? =
        DropboxLanguage.fromTag(preferences(context).getString(config.storageNamespace, null))

    fun setFallback(context: Context, config: DropboxSyncConfig, language: DropboxLanguage?) {
        if (!config.allowFallbackLanguageSelection) return
        preferences(context).edit().apply {
            if (language == null) remove(config.storageNamespace)
            else putString(config.storageNamespace, language.tag)
        }.apply()
    }

    fun hostLocale(context: Context): Locale =
        context.resources.configuration.locales[0] ?: Locale.getDefault()

    fun effectiveLocale(context: Context, config: DropboxSyncConfig,
        fallback: DropboxLanguage? = savedFallback(context, config)): Locale {
        val host = hostLocale(context)
        val language = config.resolveLanguage(host.toLanguageTag(), fallback)
        return if (DropboxLanguage.fromTag(host.toLanguageTag()) == language) host
        else Locale.forLanguageTag(language.tag)
    }

    /** Use the host's localized context, not an unconfigured application context on older Android. */
    fun localizedContext(context: Context, config: DropboxSyncConfig,
        fallback: DropboxLanguage? = savedFallback(context, config)): Context {
        val locale = effectiveLocale(context, config, fallback)
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(locale))
            setLayoutDirection(locale)
        }
        return context.createConfigurationContext(configuration)
    }
}
