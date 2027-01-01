package me.manga.kira.ui.sourcecatalog

enum class SourceCatalogOriginUi {
    BUNDLED,
    VERIFIED_CACHE,
    BACKEND,
}

enum class SourceCatalogSyncStatusUi {
    ACTIVE,
    REFRESHING,
    FAILED,
}

enum class SourceCatalogSourceSyncStatusUi {
    UP_TO_DATE,
    FALLBACK_ACTIVE,
    INCOMPATIBLE_KEPT_PREVIOUS,
    REJECTED,
}

data class SourceCatalogDiagnosticsUiModel(
    val origin: SourceCatalogOriginUi,
    val syncStatus: SourceCatalogSyncStatusUi,
    val catalogRevision: Long,
    val catalogSchemaVersion: Int,
    val sourceSchemaVersion: Int,
    val generatedAt: String?,
    val manifestChecksum: String?,
    val manifestSigningKeyId: String?,
    val signatureAlgorithm: String?,
    val signatureFormat: String?,
    val previousCatalogRevision: Long?,
    val previousCatalogChecksum: String?,
    val removedSourceCount: Int,
    val inactiveSourceCount: Int,
    val activeSources: List<SourceCatalogSourceUiModel>,
    val lastAttemptAt: String? = null,
    val lastSuccessAt: String? = null,
    val nextScheduledRefreshAt: String? = null,
    val engineVersion: Int = 2,
    val lastSyncErrorCategory: String? = null,
    val lastSyncErrorReason: String? = null,
)

data class SourceCatalogSourceUiModel(
    val api: String,
    val displayName: String,
    val language: String,
    val baseUrl: String,
    val engine: String,
    val lifecycle: String,
    val order: Int,
    val sourceRevision: Long?,
    val checksum: String?,
    val signingKeyId: String?,
    val syncStatus: SourceCatalogSourceSyncStatusUi = SourceCatalogSourceSyncStatusUi.UP_TO_DATE,
    val syncDetail: String? = null,
)

/** Formats a safe, signature-free diagnostics report suitable for clipboard export. */
fun formatSourceCatalogDiagnosticsReport(model: SourceCatalogDiagnosticsUiModel): String =
    buildString {
        appendLine("Kira Source Catalog Diagnostics")
        appendLine("origin=${model.origin.name}")
        appendLine("syncStatus=${model.syncStatus.name}")
        appendLine("engineVersion=${model.engineVersion}")
        appendLine("catalogRevision=${model.catalogRevision}")
        appendLine("catalogSchemaVersion=${model.catalogSchemaVersion}")
        appendLine("sourceSchemaVersion=${model.sourceSchemaVersion}")
        model.generatedAt?.let { appendLine("generatedAt=$it") }
        model.lastAttemptAt?.let { appendLine("lastAttemptAt=$it") }
        model.lastSuccessAt?.let { appendLine("lastSuccessAt=$it") }
        model.nextScheduledRefreshAt?.let { appendLine("nextScheduledRefreshAt=$it") }
        if (model.lastSyncErrorCategory != null || model.lastSyncErrorReason != null) {
            val category = model.lastSyncErrorCategory ?: "UNKNOWN"
            val reason = model.lastSyncErrorReason.orEmpty()
            appendLine("lastSyncError=[$category] $reason".trim())
        }
        model.manifestChecksum?.let { appendLine("manifestChecksum=$it") }
        model.manifestSigningKeyId?.let { appendLine("manifestSigningKeyId=$it") }
        model.previousCatalogRevision?.let { appendLine("previousCatalogRevision=$it") }
        appendLine("removedSourceCount=${model.removedSourceCount}")
        appendLine("inactiveSourceCount=${model.inactiveSourceCount}")
        appendLine("activeSources=${model.activeSources.size}")
        model.activeSources.forEach { source ->
            val rev = source.sourceRevision?.toString() ?: "bundled"
            val detail = source.syncDetail?.let { " ($it)" }.orEmpty()
            appendLine(
                "  - ${source.api} [rev=$rev status=${source.syncStatus.name} lifecycle=${source.lifecycle}]$detail",
            )
        }
    }.trimEnd()
