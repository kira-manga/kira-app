package me.manga.kira.data.di

import me.manga.kira.presentation.features.library.domain.LibraryRepository
import me.manga.kira.presentation.features.repo_settings.domain.SourcesRepository
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Persistence facades relocated out of the retired `:sources:legacy` module.
 */
fun sourcePersistenceModule(): Module =
    module {
        single { SourcesRepository(get(), get()) }
        single { LibraryRepository(get(), get(), get(), get(), get()) }
    }
