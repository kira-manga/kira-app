package me.manga.kira.platform.locale

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import me.manga.kira.platform.storage.DataStoreHelper
import java.util.Locale

/**
 * Resolves the saved app language without mutating shared Resources or framework app locales.
 * [rawApplicationBase] must be the unwrapped base supplied to Application.attachBaseContext.
 */
class AndroidResourceLocales(
    private val rawApplicationBase: Context,
    private val dataStore: DataStoreHelper,
) {
    private val systemLocaleLock = Any()
    private var cachedSystemConfigLocales: LocaleList? = null
    private var cachedAppBaseLocales: LocaleList? = null
    private var cachedResolvedSystemLocales: LocaleList? = null

    @Volatile
    private var cachedLanguageTag: String? = null

    /**
     * Installs an in-memory cache for the persisted language tag, kept in sync by
     * [AndroidLocaleState] via `OnSharedPreferenceChangeListener` so hot `getResources()` calls
     * avoid hitting `SharedPreferences` on the main thread.
     */
    internal fun bindLanguageCache(initialTag: String): (String) -> Unit {
        cachedLanguageTag = initialTag
        return { updated -> cachedLanguageTag = updated }
    }

    /** Copies [base], preserving non-locale configuration and the existing lenient tag semantics. */
    fun configuration(
        base: Configuration,
        languageTag: String = currentLanguageTag(),
    ): Configuration {
        val locales = effectiveLocales(languageTag)
        return Configuration(base).apply { setLocales(locales) }
    }

    internal fun effectiveLocales(languageTag: String = currentLanguageTag()): LocaleList =
        if (languageTag.isBlank()) systemLocales() else LocaleList(Locale.forLanguageTag(languageTag))

    /** Reads the selection once and returns a scoped context based on current raw app resources. */
    fun snapshot(): Context =
        rawApplicationBase.createConfigurationContext(configuration(rawApplicationBase.resources.configuration))

    private fun currentLanguageTag(): String = cachedLanguageTag ?: dataStore.currentLanguage()

    private fun systemLocales(): LocaleList {
        val sysLocales = Resources.getSystem().configuration.locales
        val baseLocales = rawApplicationBase.resources.configuration.locales
        synchronized(systemLocaleLock) {
            val cached = cachedResolvedSystemLocales
            if (cached != null && cachedSystemConfigLocales == sysLocales && cachedAppBaseLocales == baseLocales) {
                return cached
            }
            val frameworkLocales =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    rawApplicationBase.getSystemService(LocaleManager::class.java)?.systemLocales
                } else {
                    null
                }
            val locales = frameworkLocales ?: sysLocales
            val resolved = if (locales.isEmpty) LocaleList(Locale.ENGLISH) else locales
            cachedSystemConfigLocales = sysLocales
            cachedAppBaseLocales = baseLocales
            cachedResolvedSystemLocales = resolved
            return resolved
        }
    }
}
