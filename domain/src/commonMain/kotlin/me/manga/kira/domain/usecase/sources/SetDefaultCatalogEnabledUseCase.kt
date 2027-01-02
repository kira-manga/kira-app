package me.manga.kira.domain.usecase.sources

import me.manga.kira.domain.repository.SourceAccessRepository

/** Enables or disables the built-in Default Kira signed catalog. */
class SetDefaultCatalogEnabledUseCase(
    private val sourceAccessRepository: SourceAccessRepository,
) {
    suspend operator fun invoke(enabled: Boolean) {
        sourceAccessRepository.setDefaultCatalogEnabled(enabled)
    }
}
