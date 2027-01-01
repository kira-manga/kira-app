package me.manga.kira.data.local

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Zero-data-loss v17 -> v18 migration introducing host-independent canonical keys, `storageUuid`,
 * normalized relative offline paths, deduplicated host-moved rows, and retirement of obsolete
 * selection/cache/cleanup tables.
 */
private const val DB_VERSION_17 = 17
private const val DB_VERSION_18 = 18

val MIGRATION_17_18: Migration =
    object : Migration(DB_VERSION_17, DB_VERSION_18) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("PRAGMA defer_foreign_keys = TRUE")
            val dbBaseUrls = readSourceBaseUrls(connection)
            val mangaMerge = migrateSavedManga(connection, dbBaseUrls)
            val chapterMerge = migrateSavedChapters(connection, dbBaseUrls, mangaMerge)
            migrateChapterDownloads(connection, mangaMerge.idRemap, chapterMerge.idRemap)
            migrateChapterArtifacts(connection, mangaMerge.idRemap, chapterMerge.idRemap)
            migrateNotifications(connection, mangaMerge.idRemap, chapterMerge.idRemap)
            migrateReaderProgress(connection, dbBaseUrls)
            migrateHistoryItems(connection, dbBaseUrls, mangaMerge.idRemap)
            migrateSourcesTable(connection)
            dropRetiredTablesAndPruneCatalog(connection)
        }
    }

private val pathListJson = Json { ignoreUnknownKeys = true }
private val pathListSerializer = ListSerializer(String.serializer())

internal fun normalizeLocalPathsJson(rawJson: String): String {
    val decoded =
        if (rawJson.isBlank() || rawJson == "[]") {
            null
        } else {
            runCatching { pathListJson.decodeFromString(pathListSerializer, rawJson) }.getOrNull()
        }
    return if (decoded == null) {
        rawJson
    } else {
        pathListJson.encodeToString(pathListSerializer, decoded.map(Migration17To18Lookup::normalizeRelativeOfflinePath))
    }
}

internal fun readSourceBaseUrls(connection: SQLiteConnection): Map<String, String> =
    connection.prepare("SELECT `name`, `baseUrl` FROM `sources`").use { stmt ->
        buildMap {
            while (stmt.step()) {
                put(stmt.getText(0), stmt.getText(1))
            }
        }
    }

internal fun migrateSourcesTable(connection: SQLiteConnection) {
    connection.execSQL("ALTER TABLE `sources` ADD COLUMN `userEditedBaseUrl` INTEGER NOT NULL DEFAULT 0")
}

internal fun dropRetiredTablesAndPruneCatalog(connection: SQLiteConnection) {
    connection.execSQL("DROP TABLE IF EXISTS `source_config_cache`")
    connection.execSQL("DROP TABLE IF EXISTS `effective_source_selection`")
    connection.execSQL("DROP TABLE IF EXISTS `source_selection_generation`")
    connection.execSQL("DROP TABLE IF EXISTS `reader_legacy_cleanup`")
    pruneOldCatalogHistory(connection)
}

private fun pruneOldCatalogHistory(connection: SQLiteConnection) {
    val retainedRevisions =
        connection
            .prepare(
                """
                SELECT m.catalogRevision, m.previousRevision
                FROM `active_source_catalog` AS a
                INNER JOIN `source_catalog_manifests` AS m ON m.catalogRevision = a.catalogRevision
                WHERE a.id = 0
                LIMIT 1
                """.trimIndent(),
            ).use { stmt ->
                if (!stmt.step()) {
                    emptyList()
                } else {
                    buildList {
                        add(stmt.getLong(0))
                        if (!stmt.isNull(1)) add(stmt.getLong(1))
                    }.distinct()
                }
            }
    if (retainedRevisions.isEmpty()) return
    val inClause = retainedRevisions.joinToString(",")
    connection.execSQL("DELETE FROM `source_catalog_manifests` WHERE `catalogRevision` NOT IN ($inClause)")
    connection.execSQL("DELETE FROM `source_catalog_entries` WHERE `catalogRevision` NOT IN ($inClause)")
    connection.execSQL(
        """
        DELETE FROM `source_revision_artifacts`
        WHERE NOT EXISTS (
            SELECT 1 FROM `source_catalog_entries` AS e
            WHERE e.api = `source_revision_artifacts`.api
              AND e.sourceRevision = `source_revision_artifacts`.sourceRevision
        )
        """.trimIndent(),
    )
}

internal fun SQLiteStatement.bindNullableText(
    index: Int,
    value: String?,
) {
    if (value == null) bindNull(index) else bindText(index, value)
}

internal fun SQLiteStatement.bindNullableLong(
    index: Int,
    value: Long?,
) {
    if (value == null) bindNull(index) else bindLong(index, value)
}
