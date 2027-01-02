package me.manga.kira.di

import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.sources.config.SourceSelectionBootstrap
import me.manga.kira.sources.runtime.CatalogSourceIdentityProvider
import me.manga.kira.sources.runtime.RoomDownloadCatalogAdmission
import me.manga.kira.sources.runtime.RoomSourceCatalogProjection
import me.manga.kira.sources.runtime.RoomSourceSelectionCommit
import org.koin.dsl.module
import org.koin.dsl.onClose

/** One selection coordinator owns durable O(1) catalog persistence and read-only identity lookup. */
internal val sourceSelectionModule = module {
    single { RoomSourceCatalogProjection(get()) }
    single { RoomSourceSelectionCommit(get(), get(), get()) }
    single { CatalogSourceIdentityProvider(catalogProvider = get()) }
    single<SourceIdentityProvider> { get<CatalogSourceIdentityProvider>() }
    single { SourceSelectionBootstrap(get(), get()) } onClose { it?.close() }
    single<DownloadCatalogAdmission> { RoomDownloadCatalogAdmission(get(), get()) }
}
