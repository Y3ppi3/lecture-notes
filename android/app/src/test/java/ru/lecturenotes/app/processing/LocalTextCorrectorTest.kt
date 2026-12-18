package ru.lecturenotes.app.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Локальная имитация ИИ-коррекции: заметные исправления там, где правило надёжно, и ничего лишнего. */
class LocalTextCorrectorTest {

    private fun fix(s: String) = LocalTextCorrector.correct(s).text

    @Test
    fun `example from the task gets spelling, comma, capital and period`() {
        val r = LocalTextCorrector.correct(
            "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место",
        )
        assertEquals(
            "Сегодня мы изучали базы данных индекс ускоряет поиск, но занимает дополнительное место.",
            r.text,
        )
        assertTrue(r.changed)
        assertTrue(r.changes.any { it.contains("севодня → сегодня") && it.contains("даных → данных") })
        assertTrue(r.changes.any { it.startsWith("Добавлено запятых: 1") })
    }

    @Test
    fun `different inputs get different meaningful corrections`() {
        assertEquals(
            "Например, индекс, в котором хранятся ключи, позволяет найти запись быстрее, чем полный просмотр.",
            fix("например индекс в котором хранятся ключи, позволяет найти запись быстрее ,чем полный просмотр"),
        )
        // «в общем» не считается вводным: «в общем случае» — не вводное сочетание.
        assertEquals("В общем это эксперимент с программой.", fix("вообщем это эксперемент с програмой"))
        assertEquals("Мы знаем, что объект создаётся заранее.", fix("мы знаем что обьект создаётся заранее"))
        assertEquals(
            "Таблицу сканируют, если индекса нет, а запросы редкие.",
            fix("таблицу сканируют если индекса нет а запросы редкие"),
        )
        assertEquals("Я не знаю, когда будет зачёт.", fix("я незнаю когда будет зачёт"))
    }

    @Test
    fun `case of the original word is kept`() {
        assertEquals("Сегодня СЕГОДНЯ сегодня здесь.", fix("Севодня СЕВОДНЯ севодня сдесь"))
    }

    @Test
    fun `whitespace, repeated words and spaces around punctuation are normalized`() {
        assertEquals("Это индекс, и он нужен.", fix("это   индекс ,и и он нужен"))
        assertEquals("Первое предложение. Второе предложение.", fix("первое предложение.второе предложение"))
    }

    @Test
    fun `correct text is left untouched`() {
        val clean = "Индекс ускоряет поиск, но занимает место. Это компромисс."
        val r = LocalTextCorrector.correct(clean)
        assertEquals(clean, r.text)
        assertFalse(r.changed)
    }

    @Test
    fun `result is stable when corrected twice`() {
        val inputs = listOf(
            "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место",
            "например индекс в котором хранятся ключи позволяет найти запись быстрее чем полный просмотр",
            "вообщем индекс нужен когда таблица большая а запросы частые",
        )
        for (s in inputs) {
            val once = fix(s)
            assertEquals(once, fix(once))
        }
    }

    @Test
    fun `empty and blank input is returned as is`() {
        assertEquals("", fix(""))
        assertEquals("   ", fix("   "))
        assertFalse(LocalTextCorrector.correct("  \n ").changed)
    }

    @Test
    fun `paragraphs are preserved and extra blank lines collapsed`() {
        assertEquals(
            "Первый абзац про индексы.\n\nВторой абзац про таблицы.",
            fix("первый абзац про индексы\n\n\n\nвторой абзац про таблицы"),
        )
    }

    @Test
    fun `line continuing in lowercase is not cut with a period`() {
        assertEquals(
            "Индекс ускоряет поиск\nпо ключу в большой таблице.",
            fix("индекс ускоряет поиск\nпо ключу в большой таблице"),
        )
    }

    @Test
    fun `markdown lists, headings and code are not broken`() {
        val input = "## индексы в бд\n- первый пункт списка тут\n- второй пункт\n```\nкод  как есть но\n```"
        assertEquals(
            "## Индексы в бд\n- первый пункт списка тут\n- второй пункт\n```\nкод  как есть но\n```",
            fix(input),
        )
    }

    @Test
    fun `links, emails, abbreviations and numbers are protected`() {
        assertEquals(
            "Смотрите https://example.com/a,b?x=1 и т.е. пример 3.14 тут.",
            fix("смотрите https://example.com/a,b?x=1 и т.е. пример 3.14 тут"),
        )
        assertEquals("Пишите на test@mail.ru до пятницы.", fix("пишите на test@mail.ru до пятницы"))
    }

    @Test
    fun `unreliable patterns are not touched`() {
        // «пункт а)»: «а» — не союз; «для того чтобы» — запятая не перед «чтобы»;
        // «каждый из которых» — правило не применяется.
        assertEquals("Смотрите пункт а) и пункт б).", fix("смотрите пункт а) и пункт б)"))
        assertEquals("Мы пришли для того чтобы учиться.", fix("мы пришли для того чтобы учиться"))
        assertEquals("Есть три таблицы каждый из которых важен.", fix("есть три таблицы каждый из которых важен"))
        // Короткие строки — скорее заголовки: точка не добавляется.
        assertEquals("Индексы", fix("индексы"))
    }

    @Test
    fun `stem rules fix all forms but keep correct words`() {
        assertEquals("Программа и программисты.", fix("програма и програмисты"))
        assertEquals("Объём и подъезд рядом.", fix("обьём и подьезд рядом"))
        assertEquals("Вьюга и семья тут.", fix("вьюга и семья тут"))
    }
}
