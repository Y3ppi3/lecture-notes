package ru.lecturenotes.app.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface LectureDao {

    // ---------- лекции ----------

    @Query("SELECT * FROM lectures WHERE workspace = :workspace ORDER BY updatedAt DESC")
    fun observeLectures(workspace: String): Flow<List<LectureEntity>>

    @Query("SELECT id FROM lectures WHERE workspace = :workspace")
    suspend fun lectureIds(workspace: String): List<Long>

    @Query("SELECT * FROM lectures WHERE id = :id")
    fun observeLecture(id: Long): Flow<LectureEntity?>

    @Query("SELECT * FROM lectures WHERE id = :id")
    suspend fun getLecture(id: Long): LectureEntity?

    @Insert
    suspend fun insertLecture(lecture: LectureEntity): Long

    @Update
    suspend fun updateLecture(lecture: LectureEntity)

    @Query("DELETE FROM lectures WHERE id = :id")
    suspend fun deleteLecture(id: Long)

    @Query("UPDATE lectures SET updatedAt = :time WHERE id = :id")
    suspend fun touchLecture(id: Long, time: Long)

    // ---------- блоки ----------

    @Query("SELECT * FROM blocks WHERE lectureId = :lectureId ORDER BY position ASC, id ASC")
    fun observeBlocks(lectureId: Long): Flow<List<BlockEntity>>

    @Query("SELECT * FROM blocks WHERE lectureId = :lectureId ORDER BY position ASC, id ASC")
    suspend fun getBlocks(lectureId: Long): List<BlockEntity>

    @Query("SELECT * FROM blocks WHERE id = :id")
    suspend fun getBlock(id: Long): BlockEntity?

    @Query("SELECT MAX(position) FROM blocks WHERE lectureId = :lectureId")
    suspend fun maxPosition(lectureId: Long): Double?

    @Query("SELECT * FROM blocks WHERE status IN ('RECORDING', 'QUEUED', 'PROCESSING')")
    suspend fun getUnfinishedBlocks(): List<BlockEntity>

    /** Голова очереди отправки: самый ранний по порядку неотправленный фрагмент этого пространства. */
    @Query(
        "SELECT blocks.* FROM blocks JOIN lectures ON lectures.id = blocks.lectureId " +
            "WHERE lectures.workspace = :workspace AND blocks.audioPath IS NOT NULL " +
            "AND blocks.status IN ('QUEUED', 'PROCESSING') ORDER BY blocks.position ASC, blocks.id ASC LIMIT 1",
    )
    suspend fun nextQueued(workspace: String): BlockEntity?

    /**
     * Текстовые блоки, «зависшие» в обработке без аудио: так помечала блок ручная ИИ-коррекция
     * в прежних версиях, и если приложение закрывалось посреди запроса, текст оставался скрыт.
     */
    @Query("UPDATE blocks SET status = 'READY', error = NULL WHERE type = 'TEXT' AND status = 'PROCESSING' AND audioPath IS NULL")
    suspend fun releaseStuckTextBlocks(): Int

    @Insert
    suspend fun insertBlock(block: BlockEntity): Long

    @Update
    suspend fun updateBlock(block: BlockEntity)

    @Delete
    suspend fun deleteBlock(block: BlockEntity)
}
