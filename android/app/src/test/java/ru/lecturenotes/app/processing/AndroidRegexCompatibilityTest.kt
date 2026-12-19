package ru.lecturenotes.app.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.Pattern

/**
 * BUG-001: Android (движок ICU) отклоняет флаг UNICODE_CHARACTER_CLASS, а JVM — нет, поэтому JVM-тесты
 * сбой не ловили. Этот тест проверяет все шаблоны корректора на правила, общие для обеих сред:
 * только поддерживаемые Android флаги и никаких \s, \d, \w, \b, которые на JVM и Android работают по-разному.
 */
class AndroidRegexCompatibilityTest {

    private val shorthand = Regex("""(?<!\\)(?:\\\\)*\\[sSdDwWbB]""")

    private fun allPatterns(): List<Pair<String, Pattern>> {
        val result = ArrayList<Pair<String, Pattern>>()
        for (field in LocalTextCorrector::class.java.declaredFields) {
            field.isAccessible = true
            when (val value = field.get(LocalTextCorrector)) {
                is Pattern -> result += field.name to value
                is List<*> -> value.forEachIndexed { i, item ->
                    if (item is Pair<*, *> && item.first is Pattern) result += "${field.name}[$i]" to item.first as Pattern
                }
            }
        }
        return result
    }

    @Test
    fun `every pattern is found`() {
        // FENCE, HEADING, LIST, QUOTE, PROTECTED, MULTI_SPACE, WORD, REPEAT, ... и правила основ слов.
        assertTrue("Найдено шаблонов: ${allPatterns().size}", allPatterns().size >= 40)
    }

    @Test
    fun `patterns use only flags supported on Android`() {
        for ((name, pattern) in allPatterns()) {
            assertEquals("$name: неподдерживаемые на Android флаги", 0, pattern.flags() and LocalTextCorrector.ANDROID_SAFE_FLAGS.inv())
        }
    }

    @Test
    fun `patterns do not use engine dependent shorthand classes`() {
        for ((name, pattern) in allPatterns()) {
            assertTrue("$name: ${pattern.pattern()}", shorthand.find(pattern.pattern()) == null)
        }
    }

    @Test
    fun `unicode whitespace and digits are handled without the unsupported flag`() {
        // Неразрывные пробелы сохраняются, но считаются пробелами: запятая перед «но» ставится.
        assertEquals(
            "Индекс\u00A0ускоряет поиск,\u202Fно занимает место.",
            LocalTextCorrector.correct("индекс\u00A0ускоряет поиск\u202Fно занимает место").text,
        )
        // Нумерованный список с арабскими цифрами распознаётся как список: маркер и регистр сохраняются.
        assertEquals("1. первый пункт списка тут", LocalTextCorrector.correct("1. первый пункт списка тут").text)
        // Адрес почты с кириллицей защищён от правил.
        assertEquals("Пишите на почта@пример.рф до пятницы.", LocalTextCorrector.correct("пишите на почта@пример.рф до пятницы").text)
    }
}
