package me.manga.kira.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "external_source_repos",
    indices = [Index(value = ["url"], unique = true)],
)
data class ExternalSourceRepoEntity(
    @PrimaryKey
    val repoId: String,
    val url: String,
    val name: String,
    val description: String? = null,
    val homepageUrl: String? = null,
    val authorName: String? = null,
    @ColumnInfo(defaultValue = "1")
    val isEnabled: Boolean = true,
    val etag: String? = null,
    val lastGoodPayloadJson: String,
    val lastGoodChecksum: String,
    val sourceCount: Int,
    val lastSyncedAt: Long,
    val lastError: String? = null,
    val addedAt: Long,
)
