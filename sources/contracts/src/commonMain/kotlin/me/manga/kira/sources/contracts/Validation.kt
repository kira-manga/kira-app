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
 * Whole-document validation is used for bundled/assembled catalogs; per-source validation
 * ([SourceConfigValidator.validateSingleSource]) enables isolated Catalog v3 and external-repo
 * admission so one invalid stanza never blocks healthy sibling sources.
 */
data class ValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
) {
    companion object {
        val OK = ValidationResult(isValid = true)

        fun failed(errors: List<String>): ValidationResult = ValidationResult(isValid = false, errors = errors)
    }
}

/** Result of validating and namespacing one untrusted external [SourceConfig]. */
sealed interface ExternalSourceValidationResult {
    data class Valid(
        val config: SourceConfig,
    ) : ExternalSourceValidationResult

    data class Invalid(
        val errors: List<String>,
    ) : ExternalSourceValidationResult
}

/**
 * Validates one untrusted external JSON [SourceConfig] under `UNTRUSTED_EXTERNAL` rules and, when
 * valid, rewrites its `api` to `ext:<repoId>:<rawApi>` and forces `enabled = false`.
 */
interface ExternalSourceValidator {
    fun validateAndNamespace(
        repoId: String,
        source: SourceConfig,
    ): ExternalSourceValidationResult
}
