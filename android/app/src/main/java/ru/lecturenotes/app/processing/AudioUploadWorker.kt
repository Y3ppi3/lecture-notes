package ru.lecturenotes.app.processing

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import retrofit2.HttpException
import retrofit2.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import ru.lecturenotes.app.AppContainer
import ru.lecturenotes.app.LectureNotesApp
import ru.lecturenotes.app.ai.AiKeysRepository
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.network.ProcessResponse
import java.io.File

/**
 * Разбирает [AudioQueue]: отправляет фрагменты по одному на распознавание и ИИ-коррекцию.
 * Если сервер недоступен — Result.retry(); WorkManager переживает закрытие приложения
 * и перезагрузку телефона.
 */
class AudioUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as LectureNotesApp).container
        container.tokens.load()
        val queue = AudioQueue(
            repo = container.repo,
            send = { upload(container, it) },
            signedIn = { container.tokens.current() != null },
        )
        return if (queue.drain()) Result.success() else Result.retry()
    }

    private suspend fun upload(container: AppContainer, block: BlockEntity): ProcessResponse {
        if (container.tokens.current() == null) throw notSignedIn()
        val s = container.settings.current()
        val config = container.aiKeys.requestConfig(s.serverUrl)
        val lecture = container.repo.getLecture(block.lectureId)
        val title = listOfNotNull(lecture?.title, lecture?.subject?.takeIf { it.isNotBlank() }).joinToString(" — ")
        return container.api.get(s.serverUrl).lecture.process(
            file = ApiClient.audioPart(File(requireNotNull(block.audioPath))),
            language = ApiClient.textPart(s.language),
            title = ApiClient.textPart(title),
            previousText = ApiClient.textPart(container.processor.previousText(block)),
            correctText = ApiClient.textPart(s.autoCorrect.toString()),
            aiConfig = config?.let { ApiClient.textPart(AiKeysRepository.encodeForRequest(it)) },
        )
    }

    /** Без сессии запрос не имеет смысла: для очереди это то же, что ответ 401. */
    private fun notSignedIn() = HttpException(Response.error<Unit>(401, "".toResponseBody()))
}
