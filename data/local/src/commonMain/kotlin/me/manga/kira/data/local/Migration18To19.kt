package me.manga.kira.data.local

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

private const val DB_VERSION_18 = 18
private const val DB_VERSION_19 = 19

/**
 * DB v18 -> v19 migration:
 * - Creates `external_source_repos` table for user-installed open JSON repositories.
 * - Adds `origin` and `repoId` columns + composite index `(origin, repoId)` to `sources`.
 * - Adds missing `notifications` indexes on `mangaId` and `notificationDate`.
 * - Installs `sources` namespace triggers enforcing OFFICIAL vs EXTERNAL isolation.
 */
val MIGRATION_18_19: Migration =
    object : Migration(DB_VERSION_18, DB_VERSION_19) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `external_source_repos` (
                    `repoId` TEXT NOT NULL,
                    `url` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `description` TEXT,
                    `homepageUrl` TEXT,
                    `authorName` TEXT,
                    `isEnabled` INTEGER NOT NULL DEFAULT 1,
                    `etag` TEXT,
                    `lastGoodPayloadJson` TEXT NOT NULL,
                    `lastGoodChecksum` TEXT NOT NULL,
                    `sourceCount` INTEGER NOT NULL,
                    `lastSyncedAt` INTEGER NOT NULL,
                    `lastError` TEXT,
                    `addedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`repoId`)
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_external_source_repos_url` " +
                    "ON `external_source_repos` (`url`)",
            )
            connection.execSQL("ALTER TABLE `sources` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'OFFICIAL'")
            connection.execSQL("ALTER TABLE `sources` ADD COLUMN `repoId` TEXT DEFAULT NULL")
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sources_origin_repoId` ON `sources` (`origin`, `repoId`)",
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notifications_mangaId` ON `notifications` (`mangaId`)",
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_notifications_notificationDate` " +
                    "ON `notifications` (`notificationDate`)",
            )
            SourcesOriginConstraints.install(connection)
        }
    }
