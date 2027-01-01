package me.manga.kira.sources.contracts

import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/**
 * Schema + referential validation of a parsed [SourceConfigDocument], run before any source from it
 * is trusted. Distinct from signature verification, which proves the bytes are authentic:
 * validation proves the *content* is well-formed and references only strategies this
 * build ships. Per-source validation ([validateSingleSource]) enables isolated activation so one
 * invalid source never blocks healthy sibling sources.
 */
interface SourceConfigValidator {
    fun validate(document: SourceConfigDocument): ValidationResult

    fun validateSingleSource(source: SourceConfig): ValidationResult =
        validate(
            SourceConfigDocument(
                schemaVersion = 1,
                revision = 1,
                sources = listOf(source),
            ),
        )
}

/**
 * Outcome of validation. [errors] is empty iff [isValid]. Per-source problems are reported as
 * messages keyed by api in the text so each bad stanza is individually diagnosable.
 *
 * Acceptance is **all-or-nothing**: `IncrementalSourceCatalogManager` rejects the entire candidate
 * when any error exists. No per-source drop or tier merge is implemented; the complete previous
 * tier remains active.
 */
data class ValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
) {
    companion object {
        val OK = ValidationResult(isValid = true)

        fun failed(errors: List<String>): ValidationResult =
            ValidationResult(isValid = false, errors = errors)
    }
}
