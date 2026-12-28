package ru.lecturenotes.app.ui.lecture

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.lecturenotes.app.AppContainer
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.data.LectureEntity
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.network.StudyFlow
import ru.lecturenotes.app.processing.AiProcessor
import ru.lecturenotes.app.processing.CorrectionPreview
import ru.lecturenotes.app.processing.CorrectionSource
import ru.lecturenotes.app.processing.LocalCorrectionUnavailable
import ru.lecturenotes.app.recording.RecorderState
import ru.lecturenotes.app.recording.RecordingService
import java.io.File

/** Состояние окна ИИ-коррекции. Пока окно открыто, текст блока не меняется. */
sealed interface CorrectionUi {
    val blockId: Long

    data class Running(override val blockId: Long, val local: Boolean) : CorrectionUi
    data class Preview(val preview: CorrectionPreview) : CorrectionUi {
        override val blockId get() = preview.blockId
    }
    data class NoChanges(override val blockId: Long, val source: CorrectionSource) : CorrectionUi
    data class Failed(override val blockId: Long, val message: String, val canRetry: Boolean) : CorrectionUi
}

class LectureViewModel(
    private val c: AppContainer,
    private val saved: SavedStateHandle,
    val lectureId: Long,
) : ViewModel() {

    val lecture: StateFlow<LectureEntity?> = c.repo.observeLecture(lectureId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val blocks: StateFlow<List<BlockEntity>> = c.repo.observeBlocks(lectureId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val online: StateFlow<Boolean> = c.connectivity.online

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    /**
     * Файл, в который системная камера сохраняет фото/видео. Хранится в SavedStateHandle:
     * пока открыта камера, система может выгрузить процесс приложения из памяти.
     */
    private var pendingCapture: String?
        get() = saved[KEY_PENDING]
        set(value) { saved[KEY_PENDING] = value }

    /** Окно ИИ-коррекции (обработка → предпросмотр / ошибка); null — окно закрыто. */
    var correction by mutableStateOf<CorrectionUi?>(null)
        private set
    private var correctionJob: Job? = null

    /** Блок, по которому сейчас идёт ИИ-коррекция (для индикатора). */
    val correctingBlockId: Long? get() = (correction as? CorrectionUi.Running)?.blockId

    fun showMessage(msg: String) {
        _messages.tryEmit(msg)
    }

    private val isRecordingHere: Boolean
        get() = RecorderState.state.value.lectureId == lectureId

    /** Изменения данных выполняются в скоупе приложения — их не прервёт закрытие экрана. */
    private fun persist(block: suspend () -> Unit) {
        c.appScope.launch { block() }
    }

    // ---------- запись ----------

    /** Возвращает false, если сейчас пишется другая лекция. */
    fun canStartRecording(): Boolean {
        val rec = RecorderState.state.value
        if (rec.isRecording && rec.lectureId != lectureId) {
            showMessage("Сейчас идёт запись другой лекции — сначала остановите её")
            return false
        }
        return true
    }

    fun startRecording(context: Context) {
        if (canStartRecording()) RecordingService.start(context, lectureId)
    }

    fun pauseRecording(context: Context) = RecordingService.pause(context)
    fun resumeRecording(context: Context) = RecordingService.resume(context)
    fun stopRecording(context: Context) = RecordingService.stop(context)

    /**
     * Позиция для нового медиа-блока. Если идёт запись этой лекции — режем аудио
     * в текущий момент, чтобы фото встало точно между фрагментами речи.
     */
    private fun mediaPosition(context: Context): Double? {
        if (!isRecordingHere) return null
        val at = System.currentTimeMillis()
        RecordingService.split(context, at)
        return at.toDouble()
    }

    // ---------- фото и видео ----------

    fun newPhotoUri(): Uri {
        val file = c.media.newImageFile(lectureId)
        pendingCapture = file.absolutePath
        return c.media.uriFor(file)
    }

    fun newVideoUri(): Uri {
        val file = c.media.newVideoFile(lectureId)
        pendingCapture = file.absolutePath
        return c.media.uriFor(file)
    }

    fun onCaptured(context: Context, success: Boolean, type: BlockType) {
        val path = pendingCapture ?: return
        pendingCapture = null
        val file = File(path)
        if (!success || !file.exists() || file.length() == 0L) {
            file.delete()
            showMessage(if (type == BlockType.IMAGE) "Съёмка отменена — фото не добавлено" else "Съёмка отменена — видео не добавлено")
            return
        }
        val position = mediaPosition(context)
        persist {
            if (type == BlockType.IMAGE) {
                // Сжатие — оптимизация: если не удалось (нехватка памяти, редкий формат), сохраняем оригинал.
                runCatching { c.media.compressImage(file) }
            }
            try {
                c.repo.addMedia(lectureId, file, type, position)
            } catch (e: Exception) {
                file.delete()
                showMessage("Не удалось сохранить снимок в лекцию")
            }
        }
    }

    fun onPicked(context: Context, uris: List<Uri>, type: BlockType) {
        if (uris.isEmpty()) return
        val position = mediaPosition(context)
        persist {
            uris.forEachIndexed { i, uri ->
                try {
                    val file = c.media.importFromUri(uri, lectureId, isVideo = type == BlockType.VIDEO)
                    c.repo.addMedia(lectureId, file, type, position?.plus(i * 0.01))
                } catch (e: IllegalArgumentException) {
                    // «Это не видеофайл», «Это не изображение», «Не удалось открыть файл».
                    showMessage(e.message ?: "Неподдерживаемый формат файла")
                } catch (e: Exception) {
                    showMessage("Не удалось добавить файл: недостаточно места или файл недоступен")
                }
            }
        }
    }

    fun addVideoLink(url: String, caption: String) {
        val u = url.trim()
        val parsed = runCatching { Uri.parse(u) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || parsed?.host.isNullOrBlank()) {
            showMessage("Ссылка должна начинаться с http:// или https://")
            return
        }
        persist { c.repo.addVideoLink(lectureId, u, caption) }
    }

    // ---------- текст ----------

    fun addText(text: String, after: BlockEntity? = null) {
        if (text.isBlank()) return
        persist {
            val pos = after?.let { c.repo.positionAfter(it) }
            c.repo.addText(lectureId, text.trim(), pos)
        }
    }

    fun updateText(block: BlockEntity, text: String) = persist {
        c.repo.getBlock(block.id)?.let { c.repo.updateBlock(it.copy(text = text.trim(), error = null)) }
    }

    fun updateCaption(block: BlockEntity, caption: String) = persist {
        c.repo.getBlock(block.id)?.let { c.repo.updateBlock(it.copy(caption = caption.trim().take(200))) }
    }

    fun restoreOriginal(block: BlockEntity) {
        val raw = block.rawText ?: return
        persist { c.repo.getBlock(block.id)?.let { c.repo.updateBlock(it.copy(text = raw)) } }
    }

    /** Запускает ИИ-коррекцию с предпросмотром. Текст блока меняется только после «Применить». */
    fun correctWithAi(block: BlockEntity) {
        if (correction is CorrectionUi.Running) return
        val local = lecture.value?.isGuest == true
        correction = CorrectionUi.Running(block.id, local)
        correctionJob = viewModelScope.launch {
            val started = System.currentTimeMillis()
            val next: CorrectionUi = try {
                val preview = c.processor.previewCorrection(block.id)
                // Локальная имитация мгновенна — коротко показываем «обработку», чтобы шаг был виден.
                if (local) delay((MIN_LOCAL_PROCESSING_MS - (System.currentTimeMillis() - started)).coerceAtLeast(0))
                if (preview.hasChanges) {
                    CorrectionUi.Preview(preview)
                } else {
                    c.processor.clearWarning(block.id)
                    CorrectionUi.NoChanges(block.id, preview.source)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiProcessor.NothingToCorrect) {
                CorrectionUi.Failed(block.id, e.message ?: "Исправлять нечего", canRetry = false)
            } catch (e: LocalCorrectionUnavailable) {
                Log.e(TAG, "Локальная коррекция недоступна", e)
                CorrectionUi.Failed(block.id, e.message ?: "Локальная коррекция недоступна", canRetry = false)
            } catch (e: Exception) {
                // Сервер недоступен или вернул ошибку: текст не тронут, запрос можно повторить.
                CorrectionUi.Failed(block.id, ApiClient.describe(e), canRetry = !local)
            } catch (e: Throwable) {
                // Любой другой сбой (в том числе Error) не должен ронять приложение: текст не изменён.
                Log.e(TAG, "Сбой ИИ-коррекции", e)
                CorrectionUi.Failed(block.id, "Не удалось выполнить коррекцию. Текст не изменён.", canRetry = !local)
            }
            correction = next
        }
    }

    fun cancelCorrection() {
        correctionJob?.cancel()
        correctionJob = null
        correction = null
    }

    /** Повтор неудачной серверной коррекции. */
    fun retryCorrection() {
        val failed = correction as? CorrectionUi.Failed ?: return
        correction = null
        val block = blocks.value.firstOrNull { it.id == failed.blockId } ?: return
        correctWithAi(block)
    }

    fun applyCorrection() {
        val p = (correction as? CorrectionUi.Preview)?.preview ?: return
        correction = null
        persist {
            if (c.processor.applyCorrection(p)) {
                showMessage("Исправление применено. Вернуть прежний текст: меню блока → «Исходный текст»")
            } else {
                showMessage("Текст изменился во время проверки — исправление не применено")
            }
        }
    }

    fun discardCorrection() {
        correction = null
        showMessage("Исправление отклонено — текст не изменён")
    }

    fun closeCorrection() {
        correction = null
    }

    fun retry(block: BlockEntity) = persist { c.processor.retry(block.id) }

    fun retryAll() = persist { c.processor.retryFailed(lectureId) }

    // ---------- задание в StudyFlow ----------

    /** Окно отправки фрагмента в StudyFlow; null — закрыто. */
    var studyFlow by mutableStateOf<StudyFlowUi?>(null)
        private set
    private var studyFlowJob: Job? = null

    fun openStudyFlow(block: BlockEntity) {
        viewModelScope.launch { studyFlow = StudyFlowUi.of(blocks.value, block.id, c.studyFlow.address()) }
    }

    fun closeStudyFlow() {
        studyFlowJob?.cancel()
        studyFlow = null
    }

    /** [onDraft] получает адрес черновика. При ошибке окно остаётся открытым: выделение не теряется. */
    fun sendToStudyFlow(address: String, fragment: String, onDraft: (String) -> Unit) {
        val open = studyFlow?.takeIf { !it.busy } ?: return
        val source = lecture.value ?: return
        studyFlow = open.copy(busy = true, error = null)
        studyFlowJob = viewModelScope.launch {
            try {
                val draft = c.studyFlow.send(address, source, fragment)
                studyFlow = null
                onDraft(draft)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                studyFlow = open.copy(busy = false, error = StudyFlow.describe(e))
            }
        }
    }

    // ---------- порядок и удаление ----------

    fun move(block: BlockEntity, direction: Int) = persist { c.repo.moveBlock(block, direction) }

    fun delete(block: BlockEntity) = persist { c.repo.deleteBlock(block) }

    fun rename(title: String, subject: String) = persist { c.repo.renameLecture(lectureId, title, subject) }

    fun deleteLecture(onDone: () -> Unit) {
        if (isRecordingHere) {
            showMessage("Остановите запись перед удалением")
            return
        }
        viewModelScope.launch {
            c.repo.deleteLecture(lectureId)
            onDone()
        }
    }

    fun uriFor(path: String): Uri = c.media.uriFor(File(path))

    /** Файл фото/видео/аудио на месте? Если нет — сообщение вместо пустого просмотрщика. */
    fun mediaAvailable(path: String?, missingMessage: String): Boolean {
        val ok = path != null && File(path).let { it.exists() && it.length() > 0 }
        if (!ok) showMessage(missingMessage)
        return ok
    }

    private companion object {
        const val KEY_PENDING = "pending_capture"
        const val MIN_LOCAL_PROCESSING_MS = 700L
        const val TAG = "LectureNotes"
    }
}
