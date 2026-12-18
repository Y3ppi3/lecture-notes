package ru.lecturenotes.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import ru.lecturenotes.app.LectureNotesApp
import ru.lecturenotes.app.MainActivity
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.data.Workspace

/**
 * Сквозной сценарий демо-режима на настоящем интерфейсе (MainActivity, Compose), без сети и сервера:
 * вход без аккаунта → пример лекции → ИИ-коррекция с предпросмотром → применить → вернуть исходник;
 * удаление с подтверждением. Выполняется в Robolectric (JVM), не на устройстве.
 */
@RunWith(AndroidJUnit4::class)
// Размер обычного телефона (по умолчанию Robolectric — 320×470 dp).
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@ConscryptMode(ConscryptMode.Mode.OFF)
class DemoFlowUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val container get() = (rule.activity.application as LectureNotesApp).container

    @Before
    fun startSignedOut() {
        // DataStore — синглтон процесса, флаг демо-режима мог остаться от предыдущего теста.
        runBlocking { container.mode.setGuest(false) }
    }

    /**
     * Ждёт появления текста. Главный looper Robolectric «на паузе»: его часы идут, только если их двигать,
     * поэтому задержки (например, короткая «обработка» ИИ) продвигаются явно.
     */
    private fun waitForText(text: String, substring: Boolean = false) =
        rule.waitUntil(10_000) {
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            rule.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()
        }

    @Test
    fun guestCanCreateLectureAndCorrectTextWithoutBackend() {
        // 1. Экран входа: есть вход без аккаунта.
        waitForText("Продолжить без аккаунта (демо-режим)")
        rule.onNodeWithText("Продолжить без аккаунта (демо-режим)").performScrollTo().performClick()

        // 2. Список лекций демо-режима.
        waitForText("Демо-режим · без сервера и интернета")
        assertEquals(Workspace.GUEST, container.mode.workspace.value)

        // 3–4. Лекция с заметкой (в Robolectric диалоги с полями ввода не дают Compose «успокоиться»,
        // поэтому создание лекции и набор текста проверяются на устройстве; здесь — через репозиторий).
        runBlocking {
            val id = container.repo.createLecture("Базы данных", "", Workspace.GUEST)
            container.repo.addText(id, "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место")
        }
        waitForText("Базы данных")
        rule.onNodeWithText("Базы данных").performClick()
        waitForText("севодня мы изучали", substring = true)

        // 5. ИИ-коррекция: обработка → предпросмотр с честной подписью.
        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Исправить с ИИ").performClick()
        waitForText("Предложенные исправления")
        rule.onNodeWithText("Демо-режим: локальная имитация ИИ", substring = true).assertIsDisplayed()

        // 6. Применить → текст исправлен и сохранён, исходник доступен.
        rule.onNodeWithText("Применить").performClick()
        waitForText("Сегодня мы изучали базы данных", substring = true)
        val block = runBlocking {
            val lecture = container.repo.observeLectures(Workspace.GUEST).first().single()
            container.repo.getBlocks(lecture.id).single { it.type == BlockType.TEXT }
        }
        assertTrue(block.text.startsWith("Сегодня мы изучали базы данных"))
        assertTrue(block.rawText!!.startsWith("севодня"))

        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Исходный текст").performClick()
        waitForText("севодня мы изучали", substring = true)
        // 7. Вернуть исходный вариант после применения.
        rule.onNodeWithText("Вернуть этот вариант").performClick()
        rule.waitUntil(10_000) {
            runBlocking { container.repo.getBlock(block.id)!!.text.startsWith("севодня") }
        }
    }

    @Test
    fun exampleLectureOpensAndBlockDeletionNeedsConfirmation() {
        waitForText("Продолжить без аккаунта (демо-режим)")
        rule.onNodeWithText("Продолжить без аккаунта (демо-режим)").performScrollTo().performClick()
        waitForText("Открыть пример лекции")
        rule.onNodeWithText("Открыть пример лекции").performClick()
        waitForText("севодня мы изучали", substring = true)

        val lectureId = runBlocking {
            container.repo.observeLectures(Workspace.GUEST).first().single().id
        }
        val before = runBlocking { container.repo.getBlocks(lectureId).size }

        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Удалить").performClick()
        // Подтверждение: блок ещё на месте.
        waitForText("Удалить текст?")
        assertEquals(before, runBlocking { container.repo.getBlocks(lectureId).size })
        rule.onNodeWithText("Отмена").performClick()
        assertEquals(before, runBlocking { container.repo.getBlocks(lectureId).size })

        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Удалить").performClick()
        waitForText("Удалить текст?")
        rule.onNode(hasText("Удалить")).performClick()
        rule.waitUntil(10_000) { runBlocking { container.repo.getBlocks(lectureId).size } == before - 1 }
    }
}
