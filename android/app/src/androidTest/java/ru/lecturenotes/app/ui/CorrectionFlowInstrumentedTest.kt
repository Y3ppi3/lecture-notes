package ru.lecturenotes.app.ui

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.lecturenotes.app.LectureNotesApp
import ru.lecturenotes.app.MainActivity
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.data.Workspace

/**
 * BUG-001, сценарий из отчёта на устройстве: демо-режим → лекция → текст → «Исправить с ИИ» →
 * предпросмотр → отклонить → снова → применить → вернуть исходный текст. Всё через интерфейс,
 * включая создание лекции и ввод текста. Созданная лекция удаляется в конце.
 */
@RunWith(AndroidJUnit4::class)
class CorrectionFlowInstrumentedTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val container get() = (rule.activity.application as LectureNotesApp).container
    private val title = "BUG-001 ${System.currentTimeMillis()}"
    private val original = "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место"

    @Before
    fun startSignedOut() {
        runBlocking { container.mode.setGuest(false) }
    }

    @After
    fun cleanUp() = runBlocking {
        container.repo.observeLectures(Workspace.GUEST).first()
            .filter { it.title == title }
            .forEach { container.repo.deleteLecture(it.id) }
    }

    private fun waitForText(text: String, substring: Boolean = false) =
        rule.waitUntil(15_000) {
            rule.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()
        }

    private fun block(): BlockEntity = runBlocking {
        val lecture = container.repo.observeLectures(Workspace.GUEST).first().single { it.title == title }
        container.repo.getBlocks(lecture.id).single { it.type == BlockType.TEXT }
    }

    private fun startCorrection() {
        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Исправить с ИИ").performClick()
        waitForText("Предложенные исправления")
        rule.onNodeWithText("Демо-режим: локальная имитация ИИ", substring = true).assertExists()
    }

    @Test
    fun previewDiscardApplyAndRestoreWorkOnDevice() {
        waitForText("Продолжить без аккаунта (демо-режим)")
        rule.onNodeWithText("Продолжить без аккаунта (демо-режим)").performScrollTo().performClick()
        waitForText("Демо-режим · без сервера и интернета")

        // Новая лекция и текст — через интерфейс.
        rule.onNodeWithText("Новая лекция", useUnmergedTree = true).performClick()
        rule.onNode(hasSetTextAction() and hasText("Тема лекции")).performTextInput(title)
        rule.onNodeWithText("Создать").performClick()
        waitForText("Лекция пока пустая")
        rule.onNodeWithContentDescription("Добавить текст").performClick()
        rule.onNode(hasSetTextAction()).performTextInput(original)
        rule.onNodeWithText("Сохранить").performClick()
        waitForText("севодня мы изучали", substring = true)

        // Предпросмотр → «Отклонить»: текст не изменился.
        startCorrection()
        rule.onNodeWithText("Отклонить").performClick()
        assertEquals(original, block().text)

        // Предпросмотр → «Применить»: исправленный текст сохранён, исходник — в rawText.
        startCorrection()
        rule.onNodeWithText("Применить").performClick()
        waitForText("Сегодня мы изучали базы данных", substring = true)
        val applied = block()
        assertEquals(
            "Сегодня мы изучали базы данных индекс ускоряет поиск, но занимает дополнительное место.",
            applied.text,
        )
        assertEquals(original, applied.rawText)

        // «Исходный текст» → «Вернуть этот вариант».
        rule.onAllNodesWithContentDescription("Действия").onFirst().performClick()
        rule.onNodeWithText("Исходный текст").performClick()
        rule.onNodeWithText("Вернуть этот вариант").performClick()
        rule.waitUntil(15_000) { block().text == original }
        assertTrue(block().rawText != null)
    }
}
