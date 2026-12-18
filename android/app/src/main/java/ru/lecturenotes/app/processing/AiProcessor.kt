package ru.lecturenotes.app.processing

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.lecturenotes.app.ai.AiKeysRepository
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockStatus
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.data.LectureRepository
import ru.lecturenotes.app.data.SettingsRepository
import ru.lecturenotes.app.network.ApiClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Обработка аудиофрагментов и ИИ-коррекция текста.
 *
 * Лекции аккаунта: фрагменты уходят на сервер через WorkManager — задачи переживают закрытие
 * приложения и перезагрузку телефона, ждут сети и повторяются с экспоненциальной задержкой;
 * фрагменты идут одной цепочкой строго по порядку — каждому нужен контекст из предыдущего.
 *
 * Лекции демо-режима: всё локально, без сети — аудио сохраняется, расшифровка демонстрационная
 * ([DemoTranscriber]), коррекция — локальная имитация ([LocalDemoCorrectionService]).
 */
class AiProcessor(
    private val context: Context,
    private val repo: LectureRepository,
    private val settings: SettingsRepository,
    private val api: ApiClient,
    private val aiKeys: AiKeysRepository,
    private val scope: CoroutineScope,
) {
    private val workManager get() = WorkManager.getInstance(context)
    private val localCorrection = LocalDemoCorrectionService()
    private val remoteCorrection = RemoteCorrectionService(api, settings, aiKeys)
    private val localQueue = Mutex()

    /** Фрагмент записан: лекции демо-режима обрабатываются на телефоне, остальные — сервером. */
    fun enqueueAudio(blockId: Long) {
        scope.launch {
            val block = repo.getBlock(blockId) ?: return@launch
            if (repo.isGuestLecture(block.lectureId)) transcribeLocally(blockId) else enqueueUpload(blockId)
        }
    }

    private fun enqueueUpload(blockId: Long) {
        val request = OneTimeWorkRequestBuilder<AudioUploadWorker>()
            .setInputData(workDataOf(AudioUploadWorker.KEY_BLOCK_ID to blockId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /**
     * Демо-режим: аудио остаётся в блоке (его можно прослушать), а текстом становится
     * учебный фрагмент [DemoTranscriber]. Интерфейс помечает блок как демо-расшифровку.
     */
    private suspend fun transcribeLocally(blockId: Long) = localQueue.withLock {
        val block = repo.getBlock(blockId) ?: return@withLock
        if (block.status == BlockStatus.READY) return@withLock
        val audio = block.audioPath?.let(::File)
        if (audio == null || !audio.exists() || audio.length() == 0L) {
            repo.updateBlock(block.copy(status = BlockStatus.ERROR, error = "Аудиофайл не найден"))
            return@withLock
        }
        repo.updateBlock(block.copy(status = BlockStatus.PROCESSING, error = null))
        delay(LOCAL_TRANSCRIBE_DELAY_MS) // чтобы на показе было видно состояние «обработка»
        val index = repo.getBlocks(block.lectureId)
            .count { it.type == BlockType.TEXT && it.audioPath != null && it.position < block.position }
        val text = DemoTranscriber.sampleFor(index)
        val fresh = repo.getBlock(blockId) ?: return@withLock // блок удалили, пока ждали
        repo.updateBlock(fresh.copy(text = text, rawText = null, status = BlockStatus.READY, error = null))
    }

    /** Повтор для блока в статусе ERROR (кнопка «Повторить»). */
    suspend fun retry(blockId: Long) {
        val block = repo.getBlock(blockId) ?: return
        repo.updateBlock(block.copy(status = BlockStatus.PROCESSING, error = null))
        enqueueAudio(blockId)
    }

    /**
     * При запуске приложения. Фрагменты демо-режима всегда доделываются локально.
     * Фрагменты аккаунта: если очередь WorkManager пуста, а блоки «в обработке» остались
     * (например, задачи отменила система), ставим их заново.
     */
    suspend fun resumePending() = withContext(Dispatchers.IO) {
        val pending = repo.getUnfinishedBlocks()
            .filter { it.status == BlockStatus.PROCESSING && it.audioPath != null }
            .sortedBy { it.position }
        val (guest, account) = pending.partition { repo.isGuestLecture(it.lectureId) }
        guest.forEach { enqueueAudio(it.id) }
        if (account.isEmpty()) return@withContext
        val active = workManager.getWorkInfosForUniqueWork(QUEUE).get()
            .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
        if (!active) account.forEach { enqueueUpload(it.id) }
    }

    fun cancelAll() {
        workManager.cancelAllWorkByTag(TAG)
    }

    // ---------- ИИ-коррекция текста с предпросмотром ----------

    /** Блок нельзя исправить: его нет, он не текстовый или пустой. */
    class NothingToCorrect(message: String) : Exception(message)

    /**
     * Готовит исправление, **не меняя** блок: результат показывается пользователю, и только
     * [applyCorrection] записывает его. Поэтому прерванная коррекция не может «заморозить» текст.
     *
     * Лекции демо-режима и [forceLocal] — локальная имитация, остальные — сервер.
     * Ошибки сервера пробрасываются (сообщение — через [ApiClient.describe]).
     */
    suspend fun previewCorrection(blockId: Long, forceLocal: Boolean = false): CorrectionPreview {
        val block = repo.getBlock(blockId) ?: throw NothingToCorrect("Блок не найден — возможно, он удалён")
        if (block.type != BlockType.TEXT) throw NothingToCorrect("Исправлять можно только текст")
        if (block.text.isBlank()) throw NothingToCorrect("Блок пустой — исправлять нечего")
        val service = if (forceLocal || repo.isGuestLecture(block.lectureId)) localCorrection else remoteCorrection
        val lecture = repo.getLecture(block.lectureId)
        val ctx = CorrectionContext(title = lecture?.title, previousText = previousText(block))
        val (corrected, changes) = withContext(Dispatchers.Default) { service.correct(block.text, ctx) }
        return CorrectionPreview(block.id, block.text, corrected, service.source, changes)
    }

    /**
     * Записывает принятое исправление. Исходный текст сохраняется в rawText (самый первый вариант),
     * чтобы его можно было вернуть через «Исходный текст». Возвращает false, если блок удалён
     * или его текст успел измениться (тогда ничего не перезаписывается).
     */
    suspend fun applyCorrection(preview: CorrectionPreview): Boolean {
        val fresh = repo.getBlock(preview.blockId) ?: return false
        if (fresh.text != preview.original) return false
        repo.updateBlock(
            fresh.copy(
                text = preview.corrected,
                rawText = fresh.rawText ?: preview.original,
                status = BlockStatus.READY,
                error = null,
            ),
        )
        return true
    }

    suspend fun previousText(block: BlockEntity): String =
        repo.getBlocks(block.lectureId)
            .filter { it.type == BlockType.TEXT && it.position < block.position && it.status == BlockStatus.READY }
            .joinToString("\n\n") { it.text }
            .takeLast(1500)

    companion object {
        const val QUEUE = "audio-processing"
        const val TAG = "audio"
        private const val LOCAL_TRANSCRIBE_DELAY_MS = 800L
    }
}
