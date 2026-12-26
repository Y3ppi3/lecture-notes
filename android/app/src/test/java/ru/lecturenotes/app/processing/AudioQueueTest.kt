package ru.lecturenotes.app.processing

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import retrofit2.HttpException
import retrofit2.Response
import ru.lecturenotes.app.data.AppDatabase
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockStatus
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.data.LectureRepository
import ru.lecturenotes.app.data.MediaStorage
import ru.lecturenotes.app.data.Workspace
import ru.lecturenotes.app.network.ProcessResponse
import java.io.File
import java.io.IOException

/** Очередь отправки фрагментов с подменёнными ответами сервера. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AudioQueueTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var repo: LectureRepository
    private var lecture = 0L

    private val sent = mutableListOf<Long>()
    private val pauses = mutableListOf<Long>()
    private val failures = mutableMapOf<Long, Int>()
    private var signedIn = true
    private var answer: (BlockEntity) -> ProcessResponse = { ok("текст ${it.id}") }

    private val queue by lazy {
        AudioQueue(repo, { sent += it.id; answer(it) }, { signedIn }, { pauses += it }, failures)
    }

    @Before
    fun setUp(): Unit = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = LectureRepository(db, MediaStorage(context))
        lecture = repo.createLecture("Лекция", "")
    }

    @After
    fun tearDown() = db.close()

    private fun ok(raw: String, corrected: String = "$raw.", error: String? = null) =
        ProcessResponse(raw, corrected, error)

    private fun http(code: Int, detail: String? = null, retryAfter: Int? = null): HttpException {
        val body = (detail?.let { """{"detail":"$it"}""" } ?: "<html>").toResponseBody("application/json".toMediaType())
        val raw = okhttp3.Response.Builder()
            .code(code).message("x").protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("http://localhost/").build())
            .apply { retryAfter?.let { header("Retry-After", it.toString()) } }
            .build()
        return HttpException(Response.error<Any>(body, raw))
    }

    private suspend fun fragment(position: Double, workspaceLecture: Long = lecture): Long {
        val file = File.createTempFile("rec", ".m4a").apply { writeBytes(ByteArray(64) { 1 }) }
        return repo.addBlock(
            BlockEntity(
                lectureId = workspaceLecture, position = position, type = BlockType.TEXT,
                status = BlockStatus.QUEUED, audioPath = file.absolutePath,
            ),
        )
    }

    private suspend fun block(id: Long) = repo.getBlock(id)!!

    @Test
    fun sendsInLectureOrderExactlyOnce() = runBlocking {
        val third = fragment(3.0)
        val first = fragment(1.0)
        val second = fragment(2.0)

        assertTrue(queue.drain())
        assertTrue(queue.drain()) // повторный запуск ничего не отправляет заново

        assertEquals(listOf(first, second, third), sent)
        assertEquals("текст $first.", block(first).text)
        assertEquals("текст $first", block(first).rawText)
        assertEquals(BlockStatus.READY, block(third).status)
    }

    @Test
    fun guestFragmentsNeverGoToServer() = runBlocking {
        fragment(1.0, repo.createLecture("Демо", "", Workspace.GUEST))
        assertTrue(queue.drain())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun withoutNetworkTheHeadWaitsAndNothingOvertakesIt() = runBlocking {
        val first = fragment(1.0)
        val second = fragment(2.0)
        answer = { throw IOException("offline") }

        repeat(10) { assertFalse(queue.drain()) } // сколько бы ни ждали, это не ошибка

        assertEquals(List(10) { first }, sent)
        assertEquals(BlockStatus.QUEUED, block(first).status)
        assertEquals(AudioQueue.NO_SERVER, block(first).error)
        assertEquals(BlockStatus.QUEUED, block(second).status)

        sent.clear()
        answer = { ok("готово ${it.id}") }
        assertTrue(queue.drain())
        assertEquals(listOf(first, second), sent)
        assertNull(block(first).error)
    }

    @Test
    fun proxyErrorPageCountsAsNoServer() = runBlocking {
        val id = fragment(1.0)
        answer = { throw http(503) }
        repeat(8) { assertFalse(queue.drain()) }
        assertEquals(BlockStatus.QUEUED, block(id).status)
    }

    @Test
    fun correctionFailureKeepsTranscriptAndReason() = runBlocking {
        val id = fragment(1.0)
        answer = { ok("сырой текст", "сырой текст", "GigaChat: недоступен") }
        assertTrue(queue.drain())
        with(block(id)) {
            assertEquals(BlockStatus.READY, status)
            assertEquals("сырой текст", text)
            assertEquals("сырой текст", rawText)
            assertEquals("GigaChat: недоступен", error)
        }
    }

    @Test
    fun silentFragmentKeepsItsRecording() = runBlocking {
        val id = fragment(1.0)
        answer = { ok("", "") }
        assertTrue(queue.drain())
        assertEquals("", block(id).text)
        assertTrue(File(block(id).audioPath!!).exists())
    }

    @Test
    fun rejectedKeyIsShownAtOnceAndQueueContinues() = runBlocking {
        val first = fragment(1.0)
        val second = fragment(2.0)
        answer = { if (it.id == first) throw http(424, "SaluteSpeech: ключ не подошёл") else ok("дальше") }

        assertTrue(queue.drain())

        assertEquals(BlockStatus.ERROR, block(first).status)
        assertEquals("SaluteSpeech: ключ не подошёл", block(first).error)
        assertEquals(BlockStatus.READY, block(second).status)
    }

    @Test
    fun temporaryProviderFailureIsRetriedThenReported() = runBlocking {
        val id = fragment(1.0)
        answer = { throw http(502, "SaluteSpeech: временно недоступен") }

        repeat(AudioQueue.MAX_TEMPORARY_FAILURES - 1) { assertFalse(queue.drain()) }
        assertEquals(BlockStatus.QUEUED, block(id).status)
        assertTrue(queue.drain())

        assertEquals(BlockStatus.ERROR, block(id).status)
        assertEquals("SaluteSpeech: временно недоступен", block(id).error)
    }

    @Test
    fun rateLimitWaitsButDailyQuotaFails() = runBlocking {
        val limited = fragment(1.0)
        var calls = 0
        answer = { if (calls++ == 0) throw http(429, "Много запросов", retryAfter = 7) else ok("после паузы") }
        assertTrue(queue.drain())
        assertEquals(listOf(7_000L), pauses)
        assertEquals(BlockStatus.READY, block(limited).status)

        val quota = fragment(2.0)
        answer = { throw http(429, "Достигнут суточный лимит") }
        assertTrue(queue.drain())
        assertEquals(BlockStatus.ERROR, block(quota).status)
    }

    @Test
    fun expiredSessionWaitsOnlyWhileSignedIn() = runBlocking {
        val id = fragment(1.0)
        answer = { throw http(401, "Требуется вход") }
        assertFalse(queue.drain())
        signedIn = false
        assertTrue(queue.drain())
        assertEquals(AudioQueue.SIGN_IN, block(id).error)
    }

    @Test
    fun interruptedSendReturnsToQueue() = runBlocking {
        val id = fragment(1.0)
        answer = { throw CancellationException("остановлено системой") }
        runCatching { queue.drain() }
        assertEquals(BlockStatus.QUEUED, block(id).status)
    }
}
