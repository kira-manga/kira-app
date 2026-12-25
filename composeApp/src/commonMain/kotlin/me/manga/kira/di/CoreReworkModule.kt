package me.manga.kira.di

import me.manga.kira.core.dispatchers.DefaultDispatcherProvider
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.logging.KermitLoggerAdapter
import me.manga.kira.core.logging.Logger
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Koin bindings for cross-slice rework infrastructure (no feature ownership).
 *
 * Hosts the app-wide [DispatcherProvider] and [Logger] `single` bindings consumed by every rework
 * slice (Library / Home / Sources / Settings / Backup / the `:data` repositories). Previously
 * [DispatcherProvider] lived inside [libraryReworkModule], which hid an inter-module ownership
 * coupling — dropping the Library slice would have broken every other slice's first resolve.
 * Listed first in [allReworkModules].
 *
 * Lifecycle: [DispatcherProvider] and [Logger] → `single` — pure delegation, stateless, safe to share.
 */
val coreReworkModule: Module = module {
    single<DispatcherProvider> { DefaultDispatcherProvider() }
    single<Logger> { KermitLoggerAdapter() }
}
