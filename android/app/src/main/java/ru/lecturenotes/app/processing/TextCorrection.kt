package ru.lecturenotes.app.processing

import ru.lecturenotes.app.ai.AiKeysRepository
import ru.lecturenotes.app.data.AppSettings
import ru.lecturenotes.app.data.SettingsRepository
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.network.CorrectRequest

/** Откуда пришло исправление — это показывается пользователю в окне предпросмотра. */
enum class CorrectionSource {
    /** Локальная имитация ИИ: правила и словарь, без сети и без нейросети. */
    LOCAL_DEMO,

    /** Нейросеть на сервере (или ключ пользователя через сервер). */
    SERVER,
}

/** Что предлагается вместо текста блока. Текст блока при этом ещё не изменён. */
data class CorrectionPreview(
    val blockId: Long,
    val original: String,
    val corrected: String,
    val source: CorrectionSource,
    /** Что именно исправлено (для локальной коррекции); для сервера список пуст. */
    val changes: List<String>,
) {
    val hasChanges: Boolean get() = corrected.trim() != original.trim()
}

/** Контекст для коррекции: тема лекции и конец предыдущего текста помогают нейросети с терминами. */
data class CorrectionContext(val title: String?, val previousText: String?)

/** Сервис коррекции текста. Реализации взаимозаменяемы: экран не знает, кто исправляет текст. */
interface TextCorrectionService {
    val source: CorrectionSource
    suspend fun correct(text: String, context: CorrectionContext): Pair<String, List<String>>
}

/** Локальная детерминированная имитация (см. [LocalTextCorrector]). Работает без сети. */
class LocalDemoCorrectionService : TextCorrectionService {
    override val source = CorrectionSource.LOCAL_DEMO

    override suspend fun correct(text: String, context: CorrectionContext): Pair<String, List<String>> {
        val r = try {
            LocalTextCorrector.correct(text)
        } catch (e: LinkageError) {
            // Сбой инициализации движка (например, шаблон, который не принимает среда выполнения)
            // приходит как Error. Превращаем его в обычную ошибку: текст не меняется, приложение не падает.
            throw LocalCorrectionUnavailable(e)
        }
        return r.text to r.changes
    }
}

/** Локальная коррекция не смогла запуститься на этом устройстве. Текст блока не изменён. */
class LocalCorrectionUnavailable(cause: Throwable) :
    Exception("Локальная коррекция недоступна на этом устройстве. Текст не изменён.", cause)

/** Существующая серверная коррекция: `POST /api/correct`. Нужны сеть, сервер и вход в аккаунт. */
class RemoteCorrectionService(
    private val api: ApiClient,
    private val settings: SettingsRepository,
    private val aiKeys: AiKeysRepository,
) : TextCorrectionService {
    override val source = CorrectionSource.SERVER

    override suspend fun correct(text: String, context: CorrectionContext): Pair<String, List<String>> {
        val s = settings.current()
        val resp = api.get(s.serverUrl).lecture.correct(
            CorrectionRequestFactory.build(text, s, context, aiKeys),
        )
        return resp.text to emptyList()
    }
}

private object CorrectionRequestFactory {
    suspend fun build(text: String, settings: AppSettings, context: CorrectionContext, aiKeys: AiKeysRepository) = CorrectRequest(
        text = text,
        language = settings.language,
        title = context.title,
        previousText = context.previousText?.ifBlank { null },
        aiConfig = aiKeys.requestConfig(settings.serverUrl)?.forRequest(),
    )
}
