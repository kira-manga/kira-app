package me.manga.kira.health

import kotlinx.coroutines.runBlocking
import me.manga.kira.sources.contracts.model.SourceConfig
import java.io.File
import java.time.Instant
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val options = parseCliArgs(args)
    val report = runBlocking { executeSourceHealthSuite(options) }
    writeReportOutputs(options, report)
    val exitCode = computeExitCode(options.failOn, report)
    println(
        "Source health runner completed: mode=${report.mode} sources=${report.sourcesEvaluated} " +
            "pass=${report.passedCount} hardFail=${report.hardFailedCount} " +
            "challenge=${report.challengeBlockedCount} stage6=${report.migrationDryRun.status} exit=$exitCode",
    )
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

@Suppress("LongMethod", "NestedBlockDepth")
suspend fun executeSourceHealthSuite(options: RunnerCliOptions): SourceHealthReport {
    CatalogLoader.load(options).use { loaded ->
        val selectedSources = filterSources(loaded.document.sources, options.apis)
        val results = mutableListOf<SourceHealthResult>()
        val harvestedSamples = mutableListOf<HarvestedWorkSample>()

        if (options.mode == RunnerMode.OFFLINE_DRY_RUN) {
            for (config in selectedSources) {
                results +=
                    SourceHealthResult(
                        api = config.api,
                        language = config.language,
                        baseUrl = config.baseUrl,
                        imageBase = config.imageBase,
                        overallStatus = StageStatus.PASS,
                        stages =
                            listOf(
                                StageReport(
                                    stage = "Offline Config Schema Check",
                                    status = StageStatus.PASS,
                                    elapsedMs = 0L,
                                    metrics =
                                        mapOf(
                                            "endpoints" to
                                                config.endpoints.keys
                                                    .sorted()
                                                    .joinToString(","),
                                        ),
                                ),
                            ),
                    )
            }
        } else {
            val verifier = SourceStageVerifier(document = loaded.document, uaProfile = options.uaProfile)
            for (config in selectedSources) {
                println("==> Probing source '${config.api}' (${config.baseUrl}) ...")
                val output = verifier.verifySource(config)
                results += output.result
                output.harvestedSample?.let { harvestedSamples += it }
                println(
                    "    ${config.api}: ${output.result.overallStatus} (${output.result.elapsedMs}ms) " +
                        "findings=${output.result.findings.map { it.code.name }.distinct()}",
                )
            }
        }

        val migrationDryRun =
            RoomPersistenceSimulator.runStage6MigrationDryRun(
                Stage6Inputs(
                    samples = harvestedSamples,
                    remoteCatalog = loaded.remoteCatalog,
                    signatureVerifier = loaded.signatureVerifier,
                ),
            )

        return SourceHealthReport(
            generatedAt = Instant.now().toString(),
            mode = options.mode.cliName,
            uaProfile = options.uaProfile.cliName,
            catalogBaseUrl = options.catalogBaseUrl,
            catalogOrigin = loaded.origin,
            catalogRevision = loaded.document.revision,
            sourcesEvaluated = results.size,
            passedCount = results.count { it.overallStatus == StageStatus.PASS },
            hardFailedCount = results.count { it.overallStatus == StageStatus.FAIL_HARD },
            challengeBlockedCount = results.count { it.overallStatus == StageStatus.CHALLENGE_BLOCKED },
            sources = results,
            migrationDryRun = migrationDryRun,
        )
    }
}

fun computeExitCode(
    failOn: FailOnMode,
    report: SourceHealthReport,
): Int {
    val hasHardFailure =
        report.hardFailedCount > 0 || report.migrationDryRun.status == StageStatus.FAIL_HARD
    val hasChallenge = report.challengeBlockedCount > 0
    return when (failOn) {
        FailOnMode.NEVER -> 0
        FailOnMode.HARD -> if (hasHardFailure) 1 else 0
        FailOnMode.ANY -> if (hasHardFailure || hasChallenge) 1 else 0
    }
}

private fun filterSources(
    sources: List<SourceConfig>,
    requestedApis: Set<String>,
): List<SourceConfig> {
    val active = sources.filter { it.engine == "generic" && it.lifecycle == "active" }
    if (requestedApis.isEmpty()) return active
    val lowered = requestedApis.map { it.lowercase() }.toSet()
    return active.filter { it.api.lowercase() in lowered }
}

private fun writeReportOutputs(
    options: RunnerCliOptions,
    report: SourceHealthReport,
) {
    if (options.jsonOut.isNotBlank()) {
        val jsonFile = File(options.jsonOut)
        jsonFile.parentFile?.mkdirs()
        jsonFile.writeText(ReportRenderer.renderJson(report))
    }
    if (options.mdOut.isNotBlank()) {
        val mdFile = File(options.mdOut)
        mdFile.parentFile?.mkdirs()
        mdFile.writeText(ReportRenderer.renderMarkdown(report))
    }
}
