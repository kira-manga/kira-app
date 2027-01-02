package me.manga.kira.domain.usecase.sources

import kotlinx.coroutines.flow.Flow
import me.manga.kira.domain.repository.SourceAccessRepository

/** Observes whether the built-in Default Kira signed catalog is enabled. */
class ObserveDefaultCatalogEnabledUseCase(
    private val sourceAccessRepository: SourceAccessRepository,
) {
    fun current(): Boolean = sourceAccessRepository.isDefaultCatalogEnabled()

    operator fun invoke(): Flow<Boolean> = sourceAccessRepository.defaultCatalogEnabled
}
