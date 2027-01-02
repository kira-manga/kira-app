package me.manga.kira.health

import kotlinx.serialization.Serializable

enum class RunnerMode(
    val cliName: String,
) {
    LIVE("live"),
    BUNDLED("bundled"),
    OFFLINE_DRY_RUN("offline-dry-run"),
    ;

    companion object {
        fun parse(raw: String): RunnerMode =
            entries.firstOrNull { it.cliName.equals(raw.trim(), ignoreCase = true) }
                ?: error("Unsupported --mode='$raw' (expected live|bundled|offline-dry-run)")
    }
}

enum class UaProfile(
    val cliName: String,
    val userAgent: String,
) {
    OKHTTP_5_3_2("okhttp-5.3.2", "okhttp/5.3.2"),
    OKHTTP_4_12_0("okhttp-4.12.0", "okhttp/4.12.0"),
    ;

    companion object {
        fun parse(raw: String): UaProfile =
            entries.firstOrNull { it.cliName.equals(raw.trim(), ignoreCase = true) }
                ?: error("Unsupported --ua-profile='$raw' (expected okhttp-5.3.2|okhttp-4.12.0)")
    }
}

enum class FailOnMode(
    val cliName: String,
) {
    HARD("hard"),
    ANY("any"),
    NEVER("never"),
    ;

    companion object {
        fun parse(raw: String): FailOnMode =
            entries.firstOrNull { it.cliName.equals(raw.trim(), ignoreCase = true) }
                ?: error("Unsupported --fail-on='$raw' (expected hard|any|never)")
    }
}

@Serializable
enum class FindingSeverity {
    SCHEMA_OR_PARSE_BROKEN,
    CHALLENGE_BLOCKED,
    WARNING,
    INFO,
}

@Serializable
enum class DiagnosticCode(
    val defaultSeverity: FindingSeverity,
) {
    MISSING_TRUSTED_HOST(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    OKHTTP_UA_BLOCKED_403(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    PLACEHOLDER_COVER(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    PLACEHOLDER_PAGE(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    SINGLE_PAGE_LAZY_LOAD(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    POST_REDIRECT_BROKEN(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    IMAGE_MAGIC_BYTES_INVALID(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    PARSER_EMPTY(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    CHAPTER_URL_UNNAVIGABLE(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    CHAPTER_ORDER_INVALID(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    DOMAIN_DRIFT(FindingSeverity.WARNING),
    PAGINATION_DUPLICATE_PAGE(FindingSeverity.WARNING),
    AUTH_WALL_401(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    CRYPTO_UPGRADE_426(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    PERSISTENCE_CONSTRAINT_ERROR(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    MIGRATION_ABORTED(FindingSeverity.SCHEMA_OR_PARSE_BROKEN),
    CF_CHALLENGE(FindingSeverity.CHALLENGE_BLOCKED),
    ENCRYPTED_ACCESS_REQUIRED(FindingSeverity.CHALLENGE_BLOCKED),
    NETWORK_TIMEOUT_OR_DNS(FindingSeverity.CHALLENGE_BLOCKED),
}

@Serializable
enum class StageStatus {
    PASS,
    FAIL_HARD,
    CHALLENGE_BLOCKED,
    SKIPPED,
}

@Serializable
data class ProbeTrace(
    val url: String,
    val method: String,
    val status: Int,
    val location: String? = null,
    val requestHeaderNames: List<String> = emptyList(),
    val contentType: String? = null,
    val contentLength: Long = -1L,
    val bodyPreview: String = "",
    val elapsedMs: Long = 0L,
    val cfMitigatedHeader: String? = null,
)

@Serializable
data class HealthFinding(
    val stage: String,
    val code: DiagnosticCode,
    val severity: FindingSeverity = code.defaultSeverity,
    val message: String,
    val url: String? = null,
    val status: Int? = null,
    val missingHost: String? = null,
)

@Serializable
data class StageReport(
    val stage: String,
    val status: StageStatus,
    val elapsedMs: Long,
    val metrics: Map<String, String> = emptyMap(),
    val findings: List<HealthFinding> = emptyList(),
    val traces: List<ProbeTrace> = emptyList(),
)

@Serializable
data class SourceHealthResult(
    val api: String,
    val language: String,
    val baseUrl: String,
    val imageBase: String,
    val overallStatus: StageStatus,
    val stages: List<StageReport>,
    val missingTrustedHosts: List<String> = emptyList(),
    val discoveredCdnHosts: List<String> = emptyList(),
    val findings: List<HealthFinding> = emptyList(),
    val elapsedMs: Long = 0L,
)

@Serializable
data class MigrationDryRunReport(
    val status: StageStatus,
    val seededMangaCount: Int,
    val seededChapterCount: Int,
    val seededDownloadCount: Int,
    val migratedMangaCount: Int,
    val migratedChapterCount: Int,
    val migratedDownloadCount: Int,
    val foreignKeyViolations: Int,
    val catalogUpgradeSucceeded: Boolean,
    val catalogOrigin: String,
    val catalogRevision: Long,
    val preservedRowChecksPassed: Boolean,
    val errorMessage: String? = null,
    val elapsedMs: Long = 0L,
)

@Serializable
data class ExternalRepoScenarioReport(
    val status: StageStatus,
    val externalRepoUrl: String,
    val singleSourceUrl: String? = null,
    val installedRepoIds: List<String> = emptyList(),
    val externalSourceApis: List<String> = emptyList(),
    val allSourcesOriginExternal: Boolean = false,
    val allApisNamespaced: Boolean = false,
    val foreignKeyViolations: Int = 0,
    val sources: List<SourceHealthResult> = emptyList(),
    val errorMessage: String? = null,
    val elapsedMs: Long = 0L,
)

@Serializable
data class CoexistenceScenarioReport(
    val status: StageStatus,
    val externalRepoUrl: String,
    val externalRepoId: String = "",
    val overlappingSourcePairs: List<String> = emptyList(),
    val officialSourcesVerified: List<SourceHealthResult> = emptyList(),
    val externalSourcesVerified: List<SourceHealthResult> = emptyList(),
    val registryResolvedBoth: Boolean = false,
    val hostTrustOfficialFirst: Boolean = false,
    val hostTrustExternalOwnExactOrigin: Boolean = false,
    val distinctSavedMangaRows: Int = 0,
    val distinctWorkKeys: Boolean = false,
    val foreignKeyViolations: Int = 0,
    val headerBucketsIsolated: Boolean = false,
    val toggleAndRefreshSucceeded: Boolean = false,
    val removeRepoLeftOfficialIntact: Boolean = false,
    val errorMessage: String? = null,
    val elapsedMs: Long = 0L,
)

@Serializable
data class SourceHealthReport(
    val schemaVersion: String = SCHEMA_VERSION,
    val generatedAt: String,
    val mode: String,
    val uaProfile: String,
    val catalogBaseUrl: String,
    val catalogOrigin: String,
    val catalogRevision: Long,
    val sourcesEvaluated: Int,
    val passedCount: Int,
    val hardFailedCount: Int,
    val challengeBlockedCount: Int,
    val sources: List<SourceHealthResult>,
    val migrationDryRun: MigrationDryRunReport,
    val externalRepoScenario: ExternalRepoScenarioReport? = null,
    val coexistenceScenario: CoexistenceScenarioReport? = null,
) {
    companion object {
        const val SCHEMA_VERSION = "source-health-report.v1"
    }
}

data class HarvestedWorkSample(
    val api: String,
    val language: String,
    val baseUrl: String,
    val previousHosts: List<String>,
    val identityHosts: List<String>,
    val title: String,
    val mangaUrl: String,
    val coverUrl: String,
    val chapterTitle: String,
    val chapterNumber: String,
    val chapterUrl: String,
    val imageBase: String = baseUrl,
)

data class RunnerCliOptions(
    val mode: RunnerMode = RunnerMode.LIVE,
    val catalogBaseUrl: String = DEFAULT_CATALOG_BASE_URL,
    val pinnedKeysRaw: String = "",
    val appVersion: String = DEFAULT_APP_VERSION,
    val apis: Set<String> = emptySet(),
    val uaProfile: UaProfile = UaProfile.OKHTTP_5_3_2,
    val jsonOut: String = DEFAULT_JSON_OUT,
    val mdOut: String = DEFAULT_MD_OUT,
    val failOn: FailOnMode = FailOnMode.HARD,
    val externalRepoUrl: String = "",
    val singleSourceUrl: String = "",
    val coexistence: Boolean = false,
) {
    companion object {
        const val DEFAULT_CATALOG_BASE_URL = "https://api.kiramanga.me"
        const val DEFAULT_APP_VERSION = "1.0.7"
        const val DEFAULT_JSON_OUT = "source-health-runner/build/reports/source-health-report.v1.json"
        const val DEFAULT_MD_OUT = "source-health-runner/build/reports/source-health-summary.md"
    }
}

@Suppress("CyclomaticComplexMethod")
fun parseCliArgs(
    args: Array<String>,
    env: Map<String, String> = System.getenv(),
): RunnerCliOptions {
    val parsed = parseFlagMap(args)
    val modeRaw = parsed["mode"] ?: env["SOURCE_HEALTH_MODE"] ?: RunnerMode.LIVE.cliName
    val baseUrl =
        parsed["catalog-base-url"]
            ?: env["SOURCE_HEALTH_CATALOG_BASE_URL"]
            ?: env["KIRA_SOURCE_CONFIG_BASE_URL"]
            ?: RunnerCliOptions.DEFAULT_CATALOG_BASE_URL
    val pinnedKeys =
        parsed["pinned-keys"]
            ?: env["SOURCE_HEALTH_PINNED_KEYS"]
            ?: env["KIRA_SOURCE_CONFIG_PINNED_KEYS"]
            ?: ""
    val appVersion =
        parsed["app-version"]
            ?: env["SOURCE_HEALTH_APP_VERSION"]
            ?: RunnerCliOptions.DEFAULT_APP_VERSION
    val apisRaw = parsed["apis"] ?: env["SOURCE_HEALTH_APIS"] ?: "all"
    val uaRaw = parsed["ua-profile"] ?: env["SOURCE_HEALTH_UA_PROFILE"] ?: UaProfile.OKHTTP_5_3_2.cliName
    val jsonOut = parsed["json-out"] ?: env["SOURCE_HEALTH_JSON_OUT"] ?: RunnerCliOptions.DEFAULT_JSON_OUT
    val mdOut = parsed["md-out"] ?: env["SOURCE_HEALTH_MD_OUT"] ?: RunnerCliOptions.DEFAULT_MD_OUT
    val failOnRaw = parsed["fail-on"] ?: env["SOURCE_HEALTH_FAIL_ON"] ?: FailOnMode.HARD.cliName
    val externalRepoUrl = parsed["external-repo-url"] ?: env["SOURCE_HEALTH_EXTERNAL_REPO_URL"] ?: ""
    val singleSourceUrl = parsed["single-source-url"] ?: env["SOURCE_HEALTH_SINGLE_SOURCE_URL"] ?: ""
    val coexistenceRaw = parsed["coexistence"] ?: env["SOURCE_HEALTH_COEXISTENCE"] ?: "false"

    val apis =
        if (apisRaw.isBlank() || apisRaw.equals("all", ignoreCase = true)) {
            emptySet()
        } else {
            apisRaw
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }

    return RunnerCliOptions(
        mode = RunnerMode.parse(modeRaw),
        catalogBaseUrl = baseUrl.trim().ifBlank { RunnerCliOptions.DEFAULT_CATALOG_BASE_URL },
        pinnedKeysRaw = pinnedKeys.trim(),
        appVersion = appVersion.trim().ifBlank { RunnerCliOptions.DEFAULT_APP_VERSION },
        apis = apis,
        uaProfile = UaProfile.parse(uaRaw),
        jsonOut = jsonOut.trim(),
        mdOut = mdOut.trim(),
        failOn = FailOnMode.parse(failOnRaw),
        externalRepoUrl = externalRepoUrl.trim(),
        singleSourceUrl = singleSourceUrl.trim(),
        coexistence = parseBooleanFlag(coexistenceRaw),
    )
}

private fun parseBooleanFlag(raw: String): Boolean = raw.trim().lowercase() in setOf("true", "1", "yes")

private fun parseFlagMap(args: Array<String>): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    var index = 0
    while (index < args.size) {
        val token = args[index]
        if (token.startsWith("--")) {
            val stripped = token.removePrefix("--")
            val eqIdx = stripped.indexOf('=')
            if (eqIdx > 0) {
                result[stripped.substring(0, eqIdx)] = stripped.substring(eqIdx + 1)
            } else if (index + 1 < args.size && !args[index + 1].startsWith("--")) {
                result[stripped] = args[index + 1]
                index++
            } else if (stripped.isNotEmpty()) {
                result[stripped] = "true"
            }
        }
        index++
    }
    return result
}
