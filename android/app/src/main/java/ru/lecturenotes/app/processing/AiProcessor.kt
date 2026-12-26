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
 * Лекции аккаунта: фрагменты уходят на сервер через [AudioQueue], которую разбирает WorkManager:
 * задача переживает закрытие приложения и перезагрузку телефона и ждёт сети. Фрагменты идут
 * строго по порядку — каждому нужен контекст из предыдущего.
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
    private val kickLock = Mutex()

    /**
     * Фрагмент записан и помечен QUEUED: лекции демо-режима обрабатываются на телефоне,
     * остальные — сервером.
     */
    fun enqueueAudio(blockId: Long) {
        scope.launch {
            val block = repo.getBlock(blockId) ?: return@launch
            if (repo.isGuestLecture(block.lectureId)) transcribeLocally(blockId) else kickQueue()
        }
    }

    /**
     * Запускает разбор очереди, если в ней что-то есть. Безопасно вызывать сколько угодно раз:
     * при новом фрагменте, возвращении сети и открытии приложения. Ожидание после неудачи
     * при этом прерывается — повтор идёт сразу.
     */
    suspend fun kickQueue() = kickLock.withLock {
        if (repo.nextQueuedUpload() == null) return@withLock
        withContext(Dispatchers.IO) {
            val jobs = workManager.getWorkInfosForUniqueWork(QUEUE).get()
            val backingOff = jobs.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
            val alreadyPlanned = jobs.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
            if (alreadyPlanned && !backingOff) return@withContext
            val request = OneTimeWorkRequestBuilder<AudioUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            val policy = if (backingOff) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
            workManager.enqueueUniqueWork(QUEUE, policy, request).result.get()
        }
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

    /** Повторная отправка записи (кнопка «Повторить»). */
    suspend fun retry(blockId: Long) {
        val block = repo.getBlock(blockId) ?: return
        if (block.audioPath == null) return
        repo.updateBlock(block.copy(status = BlockStatus.QUEUED, error = null))
        enqueueAudio(blockId)
    }

    /** «Повторить все»: например, после того как добавили ключ распознавания. */
    suspend fun retryFailed(lectureId: Long) {
        repo.getBlocks(lectureId)
            .filter { it.status == BlockStatus.ERROR && it.audioPath != null }
            .forEach { retry(it.id) }
    }

    /** При запуске приложения: доделываем всё, что осталось в очереди. */
    suspend fun resumePending() {
        repo.getUnfinishedBlocks()
            .filter { it.status != BlockStatus.RECORDING && it.audioPath != null }
            .sortedBy { it.position }
            .filter { repo.isGuestLecture(it.lectureId) }
            .forEach { enqueueAudio(it.id) }
        kickQueue()
    }

    /** Убирает пометку «ИИ-обработка не выполнена»: повторная попытка изменений не нашла. */
    suspend fun clearWarning(blockId: Long) {
        val block = repo.getBlock(blockId) ?: return
        if (block.status == BlockStatus.READY && block.error != null) repo.updateBlock(block.copy(error = null))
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
     * Лекции демо-режима — локальная имитация, остальные — сервер.
     * Ошибки сервера пробрасываются (сообщение — через [ApiClient.describe]).
     */
    suspend fun previewCorrection(blockId: Long): CorrectionPreview {
        val block = repo.getBlock(blockId) ?: throw NothingToCorrect("Блок не найден — возможно, он удалён")
        if (block.type != BlockType.TEXT) throw NothingToCorrect("Исправлять можно только текст")
        if (block.text.isBlank()) throw NothingToCorrect("Блок пустой — исправлять нечего")
        val service = if (repo.isGuestLecture(block.lectureId)) localCorrection else remoteCorrection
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
            .filter { it.text.isNotBlank() }
            .joinToString("\n\n") { it.text }
            .takeLast(1500)

    companion object {
        const val QUEUE = "audio-processing"
        const val TAG = "audio"
        private const val LOCAL_TRANSCRIBE_DELAY_MS = 800L
    }
}
