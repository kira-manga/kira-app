package me.manga.kira.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.manga.kira.data.local.entity.ExternalSourceRepoEntity

@Dao
interface ExternalSourceRepoDao {
    @Query("SELECT * FROM external_source_repos ORDER BY addedAt ASC, name ASC")
    fun observeAll(): Flow<List<ExternalSourceRepoEntity>>

    @Query("SELECT * FROM external_source_repos ORDER BY addedAt ASC, name ASC")
    suspend fun listAll(): List<ExternalSourceRepoEntity>

    @Query("SELECT * FROM external_source_repos WHERE repoId = :repoId LIMIT 1")
    suspend fun getById(repoId: String): ExternalSourceRepoEntity?

    @Query("SELECT * FROM external_source_repos WHERE url = :url LIMIT 1")
    suspend fun getByUrl(url: String): ExternalSourceRepoEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ExternalSourceRepoEntity)

    @Query("DELETE FROM external_source_repos WHERE repoId = :repoId")
    suspend fun deleteById(repoId: String): Int
}
