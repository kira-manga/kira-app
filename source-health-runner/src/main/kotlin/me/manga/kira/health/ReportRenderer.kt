package me.manga.kira.health

import kotlinx.serialization.json.Json

object ReportRenderer {
    private val prettyJson =
        Json {
            prettyPrint = true
            encodeDefaults = true
        }

    fun renderJson(report: SourceHealthReport): String {
        val body = prettyJson.encodeToString(SourceHealthReport.serializer(), report)
        return "$body\n"
    }

    @Suppress("LongMethod", "MagicNumber")
    fun renderMarkdown(report: SourceHealthReport): String =
        buildString {
            appendLine("# Kira Source Health & Migration Dry-Run Report")
            appendLine()
            appendLine("- **Schema:** `${report.schemaVersion}`")
            appendLine("- **Generated At:** `${report.generatedAt}`")
            appendLine("- **Mode:** `${report.mode}` | **UA Profile:** `${report.uaProfile}`")
            appendLine(
                "- **Catalog:** `${report.catalogOrigin}` rev `${report.catalogRevision}` (`${report.catalogBaseUrl}`)",
            )
            appendLine(
                "- **Totals:** ${report.sourcesEvaluated} sources — " +
                    "**${report.passedCount} PASS**, " +
                    "**${report.hardFailedCount} SCHEMA_OR_PARSE_BROKEN**, " +
                    "**${report.challengeBlockedCount} CHALLENGE_BLOCKED**",
            )
            appendLine()
            appendLine("## Per-Source 5-Stage Matrix")
            appendLine()
            appendLine(
                "| Source | Lang | Status | S1 Home/Covers | S2 Search | S3 Details/DB | " +
                    "S4 Chapters | S5 Pages/CDN | Diagnostics | Missing Trusted Hosts |",
            )
            appendLine("|---|---|---|---|---|---|---|---|---|---|")
            for (src in report.sources) {
                val s1 = stageBadge(src.stages.getOrNull(0)?.status)
                val s2 = stageBadge(src.stages.getOrNull(1)?.status)
                val s3 = stageBadge(src.stages.getOrNull(2)?.status)
                val s4 = stageBadge(src.stages.getOrNull(3)?.status)
                val s5 = stageBadge(src.stages.getOrNull(4)?.status)
                val codes =
                    src.findings
                        .map { it.code.name }
                        .distinct()
                        .joinToString(", ")
                        .ifEmpty { "-" }
                val missing = src.missingTrustedHosts.joinToString(", ").ifEmpty { "-" }
                appendLine(
                    "| ${src.api} | ${src.language} | **${src.overallStatus.name}** | " +
                        "$s1 | $s2 | $s3 | $s4 | $s5 | `$codes` | `$missing` |",
                )
            }
            appendLine()
            appendLine("## Stage 6: Real SQLite `MIGRATION_17_18` + `IncrementalSourceCatalogManager` Dry-Run")
            appendLine()
            val m = report.migrationDryRun
            appendLine("- **Status:** **${m.status.name}** (${m.elapsedMs}ms)")
            appendLine(
                "- **Seeded (v17):** ${m.seededMangaCount} manga, " +
                    "${m.seededChapterCount} chapters, ${m.seededDownloadCount} downloads",
            )
            appendLine(
                "- **Migrated (v18 + Catalog Refresh):** ${m.migratedMangaCount} manga, " +
                    "${m.migratedChapterCount} chapters, ${m.migratedDownloadCount} downloads",
            )
            appendLine("- **PRAGMA `foreign_key_check` violations:** `${m.foreignKeyViolations}`")
            appendLine(
                "- **Catalog Upgrade:** `succeeded=${m.catalogUpgradeSucceeded}`, " +
                    "`origin=${m.catalogOrigin}`, `revision=${m.catalogRevision}`, " +
                    "`preservedRows=${m.preservedRowChecksPassed}`",
            )
            if (!m.errorMessage.isNullOrBlank()) {
                appendLine("- **Error:** `${m.errorMessage}`")
            }
            report.externalRepoScenario?.let { scenarioA ->
                appendLine()
                appendLine("## Scenario A: External JSON Repository Live Flow")
                appendLine()
                appendLine("- **Status:** **${scenarioA.status.name}** (${scenarioA.elapsedMs}ms)")
                appendLine("- **External Repo URL:** `${scenarioA.externalRepoUrl}`")
                scenarioA.singleSourceUrl?.let { appendLine("- **Single Source URL:** `$it`") }
                appendLine("- **Installed Repo IDs:** `${scenarioA.installedRepoIds.joinToString(", ")}`")
                appendLine(
                    "- **Invariants:** `originExternal=${scenarioA.allSourcesOriginExternal}`, " +
                        "`namespaced=${scenarioA.allApisNamespaced}`, `fkViolations=${scenarioA.foreignKeyViolations}`",
                )
                appendLine("- **External Sources Verified:** `${scenarioA.sources.size}`")
                if (!scenarioA.errorMessage.isNullOrBlank()) {
                    appendLine("- **Error:** `${scenarioA.errorMessage}`")
                }
            }
            report.coexistenceScenario?.let { scenarioB ->
                appendLine()
                appendLine("## Scenario B: Dual Coexistence (Official Catalog + External JSON Repo)")
                appendLine()
                appendLine("- **Status:** **${scenarioB.status.name}** (${scenarioB.elapsedMs}ms)")
                appendLine("- **External Repo:** `${scenarioB.externalRepoUrl}` (`${scenarioB.externalRepoId}`)")
                appendLine("- **Overlapping Pairs:** `${scenarioB.overlappingSourcePairs.joinToString("; ")}`")
                appendLine(
                    "- **Security & Isolation:** `registryBoth=${scenarioB.registryResolvedBoth}`, " +
                        "`officialFirst=${scenarioB.hostTrustOfficialFirst}`, " +
                        "`externalOwnExactOrigin=${scenarioB.hostTrustExternalOwnExactOrigin}`, " +
                        "`headerBucketsIsolated=${scenarioB.headerBucketsIsolated}`",
                )
                appendLine(
                    "- **Room v19 & Lifecycle:** `distinctSavedRows=${scenarioB.distinctSavedMangaRows}`, " +
                        "`distinctWorkKeys=${scenarioB.distinctWorkKeys}`, " +
                        "`fkViolations=${scenarioB.foreignKeyViolations}`, " +
                        "`toggleAndRefresh=${scenarioB.toggleAndRefreshSucceeded}`, " +
                        "`removeRepoOfficialIntact=${scenarioB.removeRepoLeftOfficialIntact}`",
                )
                if (!scenarioB.errorMessage.isNullOrBlank()) {
                    appendLine("- **Error:** `${scenarioB.errorMessage}`")
                }
            }
            val findingsWithDetails = report.sources.filter { it.findings.isNotEmpty() }
            if (findingsWithDetails.isNotEmpty()) {
                appendLine()
                appendLine("## Detailed Diagnostics")
                appendLine()
                for (src in findingsWithDetails) {
                    appendLine("### ${src.api} (${src.overallStatus.name})")
                    if (src.discoveredCdnHosts.isNotEmpty()) {
                        appendLine("- **Discovered CDN hosts:** `${src.discoveredCdnHosts.joinToString(", ")}`")
                    }
                    if (src.missingTrustedHosts.isNotEmpty()) {
                        appendLine("- **Missing trusted hosts:** `${src.missingTrustedHosts.joinToString(", ")}`")
                    }
                    for (finding in src.findings) {
                        val urlPart = finding.url?.let { " (`$it`)" }.orEmpty()
                        appendLine(
                            "- `[${finding.severity.name}]` `${finding.code.name}` (${finding.stage}): " +
                                "${finding.message}$urlPart",
                        )
                    }
                    appendLine()
                }
            }
        }

    private fun stageBadge(status: StageStatus?): String =
        when (status) {
            StageStatus.PASS -> "PASS"
            StageStatus.FAIL_HARD -> "FAIL"
            StageStatus.CHALLENGE_BLOCKED -> "CHALLENGE"
            StageStatus.SKIPPED, null -> "SKIP"
        }
}
