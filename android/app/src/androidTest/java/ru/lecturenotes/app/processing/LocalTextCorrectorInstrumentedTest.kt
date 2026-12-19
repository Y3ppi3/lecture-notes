package ru.lecturenotes.app.processing

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * BUG-001 на настоящем Android Runtime: корректор (все его шаблоны компилируются при первом обращении)
 * выполняется движком regex Android, а не JVM. JVM- и Robolectric-тесты этот сбой не воспроизводили.
 */
@RunWith(AndroidJUnit4::class)
class LocalTextCorrectorInstrumentedTest {

    @Test
    fun runtimeRejectsUnicodeCharacterClassFlag() {
        // Причина сбоя: эта среда действительно отклоняет флаг, значит тест проверяет нужную среду.
        assertThrows(IllegalArgumentException::class.java) {
            Pattern.compile("a", Pattern.UNICODE_CHARACTER_CLASS)
        }
    }

    @Test
    fun bugReportInputIsCorrectedWithoutCrash() {
        val r = LocalTextCorrector.correct(
            "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место",
        )
        assertEquals(
            "Сегодня мы изучали базы данных индекс ускоряет поиск, но занимает дополнительное место.",
            r.text,
        )
        assertTrue(r.changes.any { it.contains("севодня → сегодня") && it.contains("даных → данных") })
    }

    @Test
    fun rulesBehaveAsOnJvm() {
        fun fix(s: String) = LocalTextCorrector.correct(s).text
        assertEquals(
            "Например, индекс, в котором хранятся ключи, позволяет найти запись быстрее, чем полный просмотр.",
            fix("например индекс в котором хранятся ключи, позволяет найти запись быстрее ,чем полный просмотр"),
        )
        assertEquals("Мы знаем, что объект создаётся заранее.", fix("мы знаем что обьект создаётся заранее"))
        assertEquals("Сегодня СЕГОДНЯ сегодня здесь.", fix("Севодня СЕВОДНЯ севодня сдесь"))
        assertEquals("Это индекс, и он нужен.", fix("это   индекс ,и и он нужен"))
        assertEquals(
            "Смотрите https://example.com/a,b?x=1 и т.е. пример 3.14 тут.",
            fix("смотрите https://example.com/a,b?x=1 и т.е. пример 3.14 тут"),
        )
        assertEquals(
            "## Индексы в бд\n- первый пункт списка тут\n```\nкод  как есть но\n```",
            fix("## индексы в бд\n- первый пункт списка тут\n```\nкод  как есть но\n```"),
        )
        assertEquals(
            "Индекс\u00A0ускоряет поиск,\u202Fно занимает место.",
            fix("индекс\u00A0ускоряет поиск\u202Fно занимает место"),
        )
        val clean = "Индекс ускоряет поиск, но занимает место. Это компромисс."
        assertFalse(LocalTextCorrector.correct(clean).changed)
        assertEquals("", fix(""))
    }

    @Test
    fun demoTranscriptsAndServiceWork() = runBlocking {
        repeat(5) { assertTrue(LocalTextCorrector.correct(DemoTranscriber.sampleFor(it)).changed) }
        val (text, changes) = LocalDemoCorrectionService().correct("севодня было интересно", CorrectionContext(null, ""))
        assertEquals("Сегодня было интересно.", text)
        assertTrue(changes.isNotEmpty())
    }
}
