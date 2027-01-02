package me.manga.kira.platform.locale

import android.content.Context
import android.content.SharedPreferences
import com.russhwolf.settings.ObservableSettings
import com.russhwolf.settings.SharedPreferencesSettings
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.platform.storage.StorageKeys

/** Application-owned locale state, available before Koin or an Activity is initialized. */
interface AndroidLocaleOwner {
    val androidLocaleState: AndroidLocaleState
}

/**
 * Bootstraps the existing settings cell from the unwrapped Application base during attach.
 * DI reuses these exact instances; resource getters never initialize or resolve Koin.
 */
class AndroidLocaleState(rawApplicationBase: Context) {
    private val sharedPreferences: SharedPreferences =
        rawApplicationBase.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE)
    val settings: ObservableSettings = SharedPreferencesSettings(sharedPreferences)
    val dataStore: DataStoreHelper = DataStoreHelper(settings)
    val resourceLocales: AndroidResourceLocales = AndroidResourceLocales(rawApplicationBase, dataStore)

    // Retained strongly for the Application lifetime (SharedPreferences keeps weak listener refs).
    private val languageChangeListener: SharedPreferences.OnSharedPreferenceChangeListener

    init {
        val updateCachedLanguage = resourceLocales.bindLanguageCache(dataStore.currentLanguage())
        languageChangeListener =
            SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
                if (key == null || key == StorageKeys.SELECTED_LANGUAGE) {
                    updateCachedLanguage(prefs.getString(StorageKeys.SELECTED_LANGUAGE, "").orEmpty())
                }
            }
        sharedPreferences.registerOnSharedPreferenceChangeListener(languageChangeListener)
    }

    private companion object {
        const val SETTINGS_NAME = "kira_settings"
    }
}

/** Returns the real Application's already-attached settings owner without consulting Koin. */
fun Context.androidLocaleState(): AndroidLocaleState =
    (applicationContext as AndroidLocaleOwner).androidLocaleState

/** Takes a fresh application-resource snapshot for one notification build, not its lifetime. */
fun Context.localizedResourceSnapshot(): Context = androidLocaleState().resourceLocales.snapshot()
