package me.manga.kira.data.repository

import com.russhwolf.settings.ObservableSettings
import com.russhwolf.settings.SettingsListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.repository.SourceAccessRepository

/**
 * Multiplatform-settings implementation of the permanent source-management UI gate and
 * independent Default Kira catalog toggle. Registers [ObservableSettings] listeners so external
 * mutations and resets reflect reactively without recreating the singleton.
 */
class SourceAccessRepositoryImpl(
    private val settings: ObservableSettings,
) : SourceAccessRepository {
    private val activationMutex = Mutex()
    private val mutableState = MutableStateFlow(readState())
    private val mutableDefaultCatalogEnabled = MutableStateFlow(readDefaultCatalogEnabled())

    @Suppress("UnusedPrivateProperty")
    private val accessVersionListener: SettingsListener =
        settings.addIntListener(SOURCE_ACCESS_VERSION_KEY, LOCKED_VERSION) { version ->
            mutableState.value = stateForVersion(version)
        }

    @Suppress("UnusedPrivateProperty")
    private val defaultCatalogListener: SettingsListener =
        settings.addBooleanListener(KEY_DEFAULT_CATALOG_ENABLED, DEFAULT_CATALOG_ENABLED_DEFAULT) { enabled ->
            mutableDefaultCatalogEnabled.value = enabled
        }

    override val state: StateFlow<SourceAccessState> = mutableState.asStateFlow()

    override val defaultCatalogEnabled: StateFlow<Boolean> = mutableDefaultCatalogEnabled.asStateFlow()

    override fun isDefaultCatalogEnabled(): Boolean = mutableDefaultCatalogEnabled.value

    override suspend fun setDefaultCatalogEnabled(enabled: Boolean) {
        activationMutex.withLock {
            settings.putBoolean(KEY_DEFAULT_CATALOG_ENABLED, enabled)
            mutableDefaultCatalogEnabled.value = enabled
            if (enabled && settings.getInt(SOURCE_ACCESS_VERSION_KEY, LOCKED_VERSION) < ACTIVATED_VERSION) {
                settings.putInt(SOURCE_ACCESS_VERSION_KEY, ACTIVATED_VERSION)
                mutableState.value = SourceAccessState.ACTIVATED
            }
        }
    }

    override suspend fun activatePermanently(): Boolean =
        activationMutex.withLock {
            if (settings.getInt(SOURCE_ACCESS_VERSION_KEY, LOCKED_VERSION) >= ACTIVATED_VERSION) {
                mutableState.value = SourceAccessState.ACTIVATED
                mutableDefaultCatalogEnabled.value = readDefaultCatalogEnabled()
                return@withLock false
            }
            settings.putInt(SOURCE_ACCESS_VERSION_KEY, ACTIVATED_VERSION)
            if (!settings.hasKey(KEY_DEFAULT_CATALOG_ENABLED)) {
                settings.putBoolean(KEY_DEFAULT_CATALOG_ENABLED, true)
            }
            mutableState.value = SourceAccessState.ACTIVATED
            mutableDefaultCatalogEnabled.value = readDefaultCatalogEnabled()
            true
        }

    private fun readState(): SourceAccessState =
        stateForVersion(settings.getInt(SOURCE_ACCESS_VERSION_KEY, LOCKED_VERSION))

    private fun stateForVersion(version: Int): SourceAccessState =
        if (version >= ACTIVATED_VERSION) {
            SourceAccessState.ACTIVATED
        } else {
            SourceAccessState.LOCKED
        }

    private fun readDefaultCatalogEnabled(): Boolean =
        settings.getBoolean(KEY_DEFAULT_CATALOG_ENABLED, DEFAULT_CATALOG_ENABLED_DEFAULT)

    private companion object {
        const val SOURCE_ACCESS_VERSION_KEY = "source_access_version"
        const val KEY_DEFAULT_CATALOG_ENABLED = "default_catalog_enabled"
        const val LOCKED_VERSION = 0
        const val ACTIVATED_VERSION = 1
        const val DEFAULT_CATALOG_ENABLED_DEFAULT = true
    }
}
