package me.manga.kira.data.sources

import me.manga.kira.data.local.dao.ExternalSourceRepoDao
import me.manga.kira.data.local.entity.ExternalSourceRepoEntity
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.ExternalRepoStore

/** Room v19 persistence implementation of [ExternalRepoStore] backed by [ExternalSourceRepoDao]. */
class RoomExternalRepoStore(
    private val dao: ExternalSourceRepoDao,
) : ExternalRepoStore {
    override suspend fun listAll(): List<ExternalRepoRecord> = dao.listAll().map { it.toRecord() }

    override suspend fun getById(repoId: String): ExternalRepoRecord? = dao.getById(repoId)?.toRecord()

    override suspend fun getByUrl(url: String): ExternalRepoRecord? = dao.getByUrl(url)?.toRecord()

    override suspend fun upsert(record: ExternalRepoRecord) {
        dao.upsert(record.toEntity())
    }

    override suspend fun delete(repoId: String) {
        dao.deleteById(repoId)
    }

    private fun ExternalSourceRepoEntity.toRecord(): ExternalRepoRecord =
        ExternalRepoRecord(
            repoId = repoId,
            url = url,
            name = name,
            description = description,
            homepageUrl = homepageUrl,
            authorName = authorName,
            isEnabled = isEnabled,
            etag = etag,
            lastGoodPayloadJson = lastGoodPayloadJson.takeIf { it.isNotBlank() },
            lastGoodChecksum = lastGoodChecksum.takeIf { it.isNotBlank() },
            sourceCount = sourceCount,
            lastSyncedAtEpochMillis = lastSyncedAt.takeIf { it > 0L },
            lastError = lastError,
            addedAtEpochMillis = addedAt,
        )

    private fun ExternalRepoRecord.toEntity(): ExternalSourceRepoEntity =
        ExternalSourceRepoEntity(
            repoId = repoId,
            url = url,
            name = name,
            description = description,
            homepageUrl = homepageUrl,
            authorName = authorName,
            isEnabled = isEnabled,
            etag = etag,
            lastGoodPayloadJson = lastGoodPayloadJson.orEmpty(),
            lastGoodChecksum = lastGoodChecksum.orEmpty(),
            sourceCount = sourceCount,
            lastSyncedAt = lastSyncedAtEpochMillis ?: 0L,
            lastError = lastError,
            addedAt = addedAtEpochMillis,
        )
}
