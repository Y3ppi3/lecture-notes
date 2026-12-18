package ru.lecturenotes.app.processing

/**
 * Какие слова и знаки в исправленном тексте новые или изменённые (для подсветки в предпросмотре).
 * Пословное сравнение через наибольшую общую подпоследовательность (LCS).
 */
object WordDiff {

    private val TOKEN = Regex("""\p{L}[\p{L}\p{N}-]*|\p{N}+|[^\s\p{L}\p{N}]""")

    /** Максимум ячеек таблицы LCS: на очень длинных текстах подсветка просто не делается. */
    private const val MAX_CELLS = 1_000_000L

    /** Диапазоны символов в [corrected], которых нет в [original] (соседние объединяются). */
    fun changedRanges(original: String, corrected: String): List<IntRange> {
        val a = TOKEN.findAll(original).map { it.value }.toList()
        val b = TOKEN.findAll(corrected).toList()
        if (b.isEmpty()) return emptyList()
        if (a.size.toLong() * b.size > MAX_CELLS) return emptyList()

        // lcs[i][j] — длина LCS для a[i..] и b[j..]
        val lcs = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                lcs[i][j] = if (a[i] == b[j].value) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
        val changed = BooleanArray(b.size)
        var i = 0
        var j = 0
        while (j < b.size) {
            when {
                i < a.size && a[i] == b[j].value -> { i++; j++ }
                i < a.size && lcs[i + 1][j] >= lcs[i][j + 1] -> i++
                else -> { changed[j] = true; j++ }
            }
        }

        val ranges = ArrayList<IntRange>()
        for ((k, token) in b.withIndex()) {
            if (!changed[k]) continue
            val range = token.range
            val prev = ranges.lastOrNull()
            // Слитно подсвечиваем соседние изменения, если между ними только пробелы.
            if (prev != null && corrected.substring(prev.last + 1, range.first).isBlank()) {
                ranges[ranges.lastIndex] = prev.first..range.last
            } else {
                ranges += range
            }
        }
        return ranges
    }
}
