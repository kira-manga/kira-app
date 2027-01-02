package me.manga.kira.data.local

import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Enforces structural namespace isolation on `sources` at the SQLite layer so official signed
 * sources and user-installed external JSON repositories can never collide or spoof one another.
 *
 * - `origin = 'OFFICIAL'` <=> `repoId IS NULL AND name NOT LIKE 'ext:%' AND instr(name, ':') = 0`
 * - `origin = 'EXTERNAL'` <=> `repoId IS NOT NULL AND name LIKE 'ext:' || repoId || ':%'`
 *   (plus exact prefix verification to guard against SQLite `LIKE` wildcards).
 */
object SourcesOriginConstraints : RoomDatabase.Callback() {
    override fun onCreate(connection: SQLiteConnection) {
        install(connection)
    }

    override fun onOpen(connection: SQLiteConnection) {
        install(connection)
    }

    internal fun install(connection: SQLiteConnection) {
        listOf("INSERT", "UPDATE").forEach { operation ->
            val triggerName = "sources_validate_origin_${operation.lowercase()}"
            connection.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS `$triggerName`
                BEFORE $operation ON `sources`
                WHEN NOT (
                    (NEW.origin = 'OFFICIAL' AND NEW.repoId IS NULL
                        AND NEW.name NOT LIKE 'ext:%' AND instr(NEW.name, ':') = 0)
                    OR
                    (NEW.origin = 'EXTERNAL' AND NEW.repoId IS NOT NULL AND length(NEW.repoId) > 0
                        AND NEW.name LIKE 'ext:' || NEW.repoId || ':%'
                        AND substr(NEW.name, 1, length(NEW.repoId) + 5) = 'ext:' || NEW.repoId || ':'
                        AND length(NEW.name) > length(NEW.repoId) + 5)
                )
                BEGIN
                    SELECT RAISE(ABORT, 'invalid source origin namespace');
                END
                """.trimIndent(),
            )
        }
    }
}
