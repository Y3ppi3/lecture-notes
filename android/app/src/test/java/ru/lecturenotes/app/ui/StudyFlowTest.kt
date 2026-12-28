package ru.lecturenotes.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import ru.lecturenotes.app.LectureNotesApp
import ru.lecturenotes.app.MainActivity
import ru.lecturenotes.app.R
import ru.lecturenotes.app.data.LectureEntity
import ru.lecturenotes.app.data.LectureLink
import ru.lecturenotes.app.data.Workspace
import ru.lecturenotes.app.network.StudyFlow
import ru.lecturenotes.app.ui.lecture.StudyFlowUi
import java.util.concurrent.TimeUnit

/** Передача фрагмента лекции в StudyFlow и возврат к лекции по ссылке. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@ConscryptMode(ConscryptMode.Mode.OFF)
class StudyFlowTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val container get() = (rule.activity.application as LectureNotesApp).container
    private val server = MockWebServer()
    private val address get() = "http://127.0.0.1:${server.port}"

    @Before
    fun setUp() {
        server.start()
        runBlocking { container.mode.setGuest(true) }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun waitForText(text: String) = rule.waitUntil(10_000) {
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun lecture(vararg texts: String): LectureEntity = runBlocking {
        val id = container.repo.createLecture("Базы данных", "", Workspace.GUEST)
        texts.forEach { container.repo.addText(id, it) }
        container.repo.getLecture(id)!!
    }

    /** Ссылка нажата в браузере, пока приложение открыто. */
    private fun open(uri: String) = rule.runOnUiThread {
        InstrumentationRegistry.getInstrumentation()
            .callActivityOnNewIntent(rule.activity, Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
    }

    @Test
    fun sendsFragmentWithLectureLinkAndNoToken() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":"abc","path":"/import/abc","saved":false}"""))
        val lecture = lecture("Решите задачи 5 и 6")

        assertEquals("$address/import/abc", container.studyFlow.send(address, lecture, "Решите задачи 5 и 6"))

        val request = server.takeRequest()
        assertEquals("/api/lecture-imports", request.path)
        assertNull(request.getHeader("Authorization"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals(
            mapOf(
                "fragment" to "Решите задачи 5 и 6",
                "lecture_title" to "Базы данных",
                "lecture_url" to "lecturenotes://lecture/${lecture.id}?created=${lecture.createdAt}",
            ),
            body,
        )
        assertEquals("$address/", container.studyFlow.address())
    }

    @Test
    fun failuresAreExplained() = runBlocking {
        val lecture = lecture("Текст")
        suspend fun fail(response: MockResponse): String {
            server.enqueue(response)
            return StudyFlow.describe(runCatching { container.studyFlow.send(address, lecture, "Текст") }.exceptionOrNull() as Exception)
        }
        assertTrue("не StudyFlow" in fail(MockResponse().setResponseCode(404)))
        assertTrue("не StudyFlow" in fail(MockResponse().setBody("<html></html>")))
        // «http://адрес» + «@example.com/…» открыл бы в браузере другой сервер.
        assertTrue("не StudyFlow" in fail(MockResponse().setBody("""{"id":"a","path":"@example.com/x","saved":false}""")))
        assertTrue("(500)" in fail(MockResponse().setResponseCode(500)))
        assertEquals("Много", fail(MockResponse().setResponseCode(429).setBody("""{"detail":"Много"}""")))
        val blank = runCatching { container.studyFlow.send(" ", lecture, "Текст") }.exceptionOrNull() as Exception
        assertTrue("Неверный адрес" in StudyFlow.describe(blank))
    }

    @Test
    fun neighbouringBlocksAreOfferedAndTheChosenOneIsSelected() = runBlocking {
        val lecture = lecture("Первый", "# Тема\n**Решите** задачи", "Третий", "Четвёртый")
        val blocks = container.repo.getBlocks(lecture.id)
        val ui = StudyFlowUi.of(blocks, blocks[1].id, "")!!
        assertEquals("Первый\n\nТема\nРешите задачи\n\nТретий", ui.text)
        assertEquals("Тема\nРешите задачи", ui.text.substring(ui.selected))
    }

    @Test
    fun menuOpensTheDialog() {
        lecture("Решите задачи 5 и 6")
        waitForText("Базы данных")
        rule.onNodeWithText("Базы данных").performClick()
        waitForText("Решите задачи")
        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Задание в StudyFlow").assertExists()
    }

    @Test
    fun linkOpensOnlyTheSameLecture() {
        val lecture = lecture("Текст лекции")
        val link = LectureLink.of(lecture)
        assertEquals(link, LectureLink.parse(Uri.parse(link.toString())))
        listOf("lecturenotes://lecture/x?created=1", "lecturenotes://lecture/1", "https://lecture/1?created=1", "lecturenotes:1")
            .forEach { assertNull(it, LectureLink.parse(Uri.parse(it))) }
        assertTrue(!link.matches(lecture, Workspace.ACCOUNT))

        waitForText("Базы данных")
        open(link.copy(createdAt = link.createdAt + 1).toString())
        rule.waitUntil(10_000) {
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            ShadowToast.getTextOfLatestToast() == rule.activity.getString(R.string.link_not_found)
        }
        open(link.toString())
        waitForText("Текст лекции")
    }
}
