package ru.lecturenotes.app.processing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockStatus
import ru.lecturenotes.app.data.LectureRepository
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.network.InsecureKeyTransport
import ru.lecturenotes.app.network.ProcessResponse
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Очередь отправки фрагментов. Сама очередь — это блоки в базе со статусом QUEUED, поэтому
 * фрагмент не может отправиться дважды, а порядок не зависит от того, кто и когда её запустил.
 * Пока первый фрагмент ждёт сети, следующие его не обгоняют.
 */
class AudioQueue(
    private val repo: LectureRepository,
    private val send: suspend (BlockEntity) -> ProcessResponse,
    private val signedIn: () -> Boolean,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Сколько раз подряд провайдер временно отказал по каждому блоку. */
    private val failures: MutableMap<Long, Int> = sharedFailures,
) {
    /** true — очередь пуста; false — повторить позже, начиная с того же фрагмента. */
    suspend fun drain(): Boolean = lock.withLock {
        while (true) {
            val block = repo.nextQueuedUpload() ?: break
            if (!process(block)) return@withLock false
        }
        true
    }

    private suspend fun process(block: BlockEntity): Boolean {
        val audio = block.audioPath?.let(::File)
        if (audio == null || !audio.exists() || audio.length() == 0L) {
            finish(block.id) { it.copy(status = BlockStatus.ERROR, error = "Аудиофайл не найден") }
            return true
        }
        finish(block.id) { it.copy(status = BlockStatus.PROCESSING, error = null) }
        return try {
            val resp = send(block)
            failures.remove(block.id)
            finish(block.id) {
                // Тишину не удаляем: вместе с блоком пропала бы и запись.
                val silent = resp.rawText.isBlank()
                it.copy(
                    text = if (silent) "" else resp.correctedText.ifBlank { resp.rawText },
                    rawText = resp.rawText,
                    status = BlockStatus.READY,
                    error = if (silent) null else resp.correctionError,
                )
            }
            true
        } catch (e: CancellationException) {
            withContext(NonCancellable) { finish(block.id) { it.copy(status = BlockStatus.QUEUED) } }
            throw e
        } catch (e: Exception) {
            onFailure(block.id, classify(e))
        }
    }

    private suspend fun onFailure(blockId: Long, failure: Failure): Boolean = when (failure) {
        is Failure.Unreachable -> {
            finish(blockId) { it.copy(status = BlockStatus.QUEUED, error = failure.message) }
            false
        }
        is Failure.RateLimited -> {
            finish(blockId) {
                it.copy(status = BlockStatus.QUEUED, error = "Много запросов подряд — продолжу через ${failure.seconds} с")
            }
            pause(failure.seconds * 1000L)
            true
        }
        is Failure.Temporary -> {
            val count = (failures[blockId] ?: 0) + 1
            if (count < MAX_TEMPORARY_FAILURES) {
                failures[blockId] = count
                finish(blockId) { it.copy(status = BlockStatus.QUEUED, error = "${failure.message}. Повторю автоматически") }
                false
            } else {
                failures.remove(blockId)
                finish(blockId) { it.copy(status = BlockStatus.ERROR, error = failure.message) }
                true
            }
        }
        is Failure.Permanent -> {
            failures.remove(blockId)
            finish(blockId) { it.copy(status = BlockStatus.ERROR, error = failure.message) }
            true
        }
    }

    private fun classify(e: Exception): Failure = when (e) {
        is IOException -> Failure.Unreachable(NO_SERVER)
        is InsecureKeyTransport -> Failure.Permanent(e.message.orEmpty())
        is SerializationException -> Failure.Temporary("Сервер прислал непонятный ответ")
        is HttpException -> classifyHttp(e)
        else -> Failure.Permanent("Непредвиденная ошибка")
    }

    private fun classifyHttp(e: HttpException): Failure {
        val code = e.code()
        val detail = ApiClient.errorDetail(e)
        val message = detail ?: "Ошибка сервера ($code)"
        val retryAfter = e.response()?.headers()?.get("Retry-After")?.toLongOrNull()
        return when {
            // Токен есть, а 401 всё равно — не удалось его обновить из-за сети.
            code == 401 && signedIn() -> Failure.Unreachable(NO_SERVER)
            code == 401 -> Failure.Permanent(SIGN_IN)
            // Лимит запросов в минуту; суточная квота приходит без Retry-After.
            code == 429 && retryAfter != null -> Failure.RateLimited(retryAfter.coerceIn(1, 60))
            // 502–504 без detail отвечает не наш сервер, а прокси перед ним.
            code in 502..504 && detail == null -> Failure.Unreachable(NO_SERVER)
            code >= 500 -> Failure.Temporary(message)
            else -> Failure.Permanent(message)
        }
    }

    /** Меняет свежую копию блока; если пользователь успел его удалить — ничего не делает. */
    private suspend fun finish(blockId: Long, change: (BlockEntity) -> BlockEntity) {
        repo.getBlock(blockId)?.let { repo.updateBlock(change(it)) }
    }

    private sealed interface Failure {
        class Unreachable(val message: String) : Failure
        class RateLimited(val seconds: Long) : Failure
        class Temporary(val message: String) : Failure
        class Permanent(val message: String) : Failure
    }

    companion object {
        const val NO_SERVER = "Нет связи с сервером — отправлю, когда он ответит"
        const val SIGN_IN = "Войдите в аккаунт и нажмите «Повторить»"
        const val MAX_TEMPORARY_FAILURES = 5
        private val lock = Mutex()
        private val sharedFailures = ConcurrentHashMap<Long, Int>()
    }
}
