package ru.lecturenotes.app.processing

import java.util.regex.Matcher
import java.util.regex.Pattern

/** Результат локальной коррекции: новый текст и человекочитаемый список того, что изменено. */
data class LocalCorrection(
    val text: String,
    val changes: List<String>,
) {
    val changed: Boolean get() = changes.isNotEmpty()
}

/**
 * Локальная **имитация** ИИ-коррекции для демонстрационного режима: работает без сети и без
 * нейросети, только по детерминированным правилам и словарю типичных ошибок.
 *
 * Принцип — консервативность: правило применяется только там, где оно почти наверняка верно;
 * всё, что правила не покрывают, остаётся как было. Что делается:
 *  - словарь распространённых орфографических ошибок (с сохранением регистра);
 *  - лишние пробелы, пробелы вокруг знаков препинания, повторы служебных слов («и и»);
 *  - запятые перед «но», «а», «зато», «чтобы», «который», «потому что», «если», «когда»,
 *    перед «что» после глаголов речи и мысли, после вводных слов в начале предложения;
 *  - заглавная буква в начале предложения и точка в конце законченной строки.
 *
 * Абзацы, строки, списки и заголовки Markdown, блоки кода, ссылки и адреса не ломаются.
 * Разбивать «сплошной» текст на предложения правила не пытаются: без языковой модели это ненадёжно.
 */
object LocalTextCorrector {

    fun correct(input: String): LocalCorrection {
        if (input.isBlank()) return LocalCorrection(input, emptyList())
        val stats = Stats()
        val lines = input.replace("\r\n", "\n").replace('\r', '\n').split('\n')

        // Строки → абзацы: несколько пустых строк подряд схлопываются в одну.
        val out = ArrayList<String>()
        var inFence = false
        var blankRun = 0
        var continuesPrevious = false
        for ((i, raw) in lines.withIndex()) {
            if (FENCE.matcher(raw).find()) {
                inFence = !inFence
                blankRun = 0
                continuesPrevious = false
                out += raw
                continue
            }
            if (inFence) {
                out += raw
                continue
            }
            if (raw.isBlank()) {
                continuesPrevious = false
                blankRun++
                if (blankRun == 1) out += "" else stats.spacing = true
                continue
            }
            blankRun = 0
            val continues = nextLineContinues(lines, i)
            out += correctLine(raw, endsSentence = !continues, continuesPrevious = continuesPrevious, stats = stats)
            continuesPrevious = continues
        }
        // Пустые строки в начале и в конце текста не нужны.
        while (out.isNotEmpty() && out.first().isEmpty()) { out.removeAt(0); stats.spacing = true }
        while (out.isNotEmpty() && out.last().isEmpty()) { out.removeAt(out.lastIndex); stats.spacing = true }

        val result = out.joinToString("\n")
        if (result == input) return LocalCorrection(input, emptyList())
        return LocalCorrection(result, stats.describe().ifEmpty { listOf("Оформление текста") })
    }

    // ---------- строка ----------

    private enum class Kind { PROSE, HEADING, LIST, TABLE }

    /** Следующая строка того же абзаца начинается со строчной буквы — значит, предложение продолжается. */
    private fun nextLineContinues(lines: List<String>, i: Int): Boolean {
        val next = lines.getOrNull(i + 1) ?: return false
        if (next.isBlank() || FENCE.matcher(next).find()) return false
        if (kindOf(next).first != Kind.PROSE) return false
        val first = next.firstOrNull { it.isLetterOrDigit() } ?: return false
        return first.isLetter() && first.isLowerCase()
    }

    private fun kindOf(line: String): Pair<Kind, Int> {
        HEADING.matcher(line).let { if (it.find()) return Kind.HEADING to it.end() }
        LIST.matcher(line).let { if (it.find()) return Kind.LIST to it.end() }
        QUOTE.matcher(line).let { if (it.find()) return Kind.PROSE to it.end() }
        if (line.trimStart().startsWith("|")) return Kind.TABLE to 0
        return Kind.PROSE to 0
    }

    private fun correctLine(raw: String, endsSentence: Boolean, continuesPrevious: Boolean, stats: Stats): String {
        val (kind, markerEnd) = kindOf(raw)
        // Маркер Markdown («## », «- », «1. », «> ») и отступ списка сохраняются как есть.
        val marker = if (kind == Kind.PROSE && markerEnd == 0) "" else raw.substring(0, markerEnd)
        val body = if (marker.isEmpty()) raw else raw.substring(markerEnd)

        val masked = Masked.of(body)
        var s = masked.text

        s = normalizeSpaces(s, stats)
        s = fixSpelling(s, stats)
        if (kind == Kind.TABLE) return marker + masked.restore(s)

        s = removeRepeatedWords(s, stats)
        s = fixPunctuationSpacing(s, stats)
        s = addIntroductoryCommas(s, stats)
        s = addConjunctionCommas(s, stats)
        // Строка-продолжение предыдущего предложения начинается со строчной — так и оставляем.
        s = capitalizeSentences(s, capitalizeFirst = kind != Kind.LIST && !continuesPrevious, stats = stats)
        if (kind == Kind.PROSE && endsSentence) s = addFinalPeriod(s, stats)

        return marker + masked.restore(s)
    }

    // ---------- пробелы ----------

    private fun normalizeSpaces(s: String, stats: Stats): String {
        val r = MULTI_SPACE.matcher(s).replaceAll(" ").trim()
        if (r != s) stats.spacing = true
        return r
    }

    // ---------- орфография ----------

    private fun fixSpelling(s: String, stats: Stats): String {
        // 1) Слитные / раздельные написания и словарь целых слов (ключи могут содержать пробел или дефис).
        var text = replaceAll(PHRASES, s) { m ->
            val found = m.group()
            val fixed = DICTIONARY[found.lowercase()] ?: return@replaceAll found
            val withCase = matchCase(found, fixed)
            stats.spelling(found, withCase)
            withCase
        }
        // 2) Правила по основам слов: «програм-» → «программ-», «обь-» → «объ-» и т. п.
        text = replaceAll(WORD, text) { m ->
            val word = m.group()
            val lower = word.lowercase()
            if (lower in STEM_EXCEPTIONS) return@replaceAll word
            var fixed = lower
            for ((pattern, replacement) in STEM_RULES) {
                fixed = pattern.matcher(fixed).replaceFirst(replacement)
            }
            if (fixed == lower) word else matchCase(word, fixed).also { stats.spelling(word, it) }
        }
        return text
    }

    /** Переносит регистр исходного слова на исправленное: «Севодня» → «Сегодня», «ДАНЫХ» → «ДАННЫХ». */
    private fun matchCase(original: String, fixed: String): String {
        val letters = original.filter(Char::isLetter)
        return when {
            letters.length > 1 && letters.all(Char::isUpperCase) -> fixed.uppercase()
            letters.firstOrNull()?.isUpperCase() == true -> fixed.replaceFirstChar(Char::uppercaseChar)
            else -> fixed
        }
    }

    // ---------- повторы ----------

    private fun removeRepeatedWords(s: String, stats: Stats): String =
        replaceAll(REPEAT, s) { m ->
            val first = m.group(1).orEmpty()
            if (first.lowercase() in REPEATABLE) {
                stats.repeats++
                first
            } else {
                m.group()
            }
        }

    // ---------- знаки препинания ----------

    private fun fixPunctuationSpacing(s: String, stats: Stats): String {
        var r = s
        r = SPACE_BEFORE_PUNCT.matcher(r).replaceAll("$1") // «слово ,» → «слово,»
        r = SPACE_AFTER_OPEN.matcher(r).replaceAll("$1") // «( слово» → «(слово»
        r = DOUBLE_COMMA.matcher(r).replaceAll(",")
        r = NO_SPACE_AFTER_COMMA.matcher(r).replaceAll("$1 $2") // «слово,слово» → «слово, слово»
        r = NO_SPACE_AFTER_STOP.matcher(r).replaceAll("$1 ") // «конец.начало» → «конец. начало»
        r = HYPHEN_AS_DASH.matcher(r).replaceAll(" — ") // «слово - слово» → «слово — слово»
        if (r != s) stats.punctuationSpacing = true
        return r
    }

    /** Вводные слова в начале предложения: «Например индекс…» → «Например, индекс…». */
    private fun addIntroductoryCommas(s: String, stats: Stats): String =
        replaceAll(INTRODUCTORY, s) { m ->
            stats.commas++
            m.group(1).orEmpty() + m.group(2).orEmpty() + ","
        }

    private data class Word(val text: String, val lower: String, val start: Int, val end: Int)

    /** Запятые перед союзами и союзными словами — только в надёжных случаях. */
    private fun addConjunctionCommas(s: String, stats: Stats): String {
        val words = ArrayList<Word>()
        val m = WORD.matcher(s)
        while (m.find()) words += Word(m.group(), m.group().lowercase(), m.start(), m.end())

        /** Между словами только пробел (нет знаков и разметки) — значит, запятой ещё нет. */
        fun plainGap(i: Int): Boolean {
            if (i <= 0) return false
            val gap = s.substring(words[i - 1].end, words[i].start)
            return gap.isNotEmpty() && gap.isBlank()
        }

        /** После слова идёт ещё слово (а не конец строки, скобка или знак: «пункт а)»). */
        fun followedByWord(i: Int): Boolean {
            val next = words.getOrNull(i + 1) ?: return false
            val gap = s.substring(words[i].end, next.start)
            return gap.isNotEmpty() && gap.isBlank()
        }

        val insertAt = sortedSetOf<Int>()
        for (i in 1 until words.size) {
            val w = words[i].lower
            val prev = words[i - 1].lower
            val prev2 = words.getOrNull(i - 2)?.lower
            if (!followedByWord(i)) continue
            val target: Int? = when {
                w in ADVERSATIVE -> i.takeIf { prev !in NO_COMMA_BEFORE_CONJ }
                w == "чтобы" -> i.takeIf { prev !in NO_COMMA_BEFORE_CHTOBY }
                w == "если" || w == "когда" -> i.takeIf { prev !in NO_COMMA_BEFORE_SUBORD }
                w == "потому" && words.getOrNull(i + 1)?.lower == "что" ->
                    i.takeIf { prev !in NO_COMMA_BEFORE_SUBORD }
                w == "что" -> i.takeIf { prev in VERBS_BEFORE_CHTO }
                RELATIVE.matcher(w).matches() -> when {
                    prev in NO_COMMA_BEFORE_CONJ -> null
                    prev in PREPOSITIONS -> (i - 1).takeIf { prev2 != null && prev2 !in QUANTIFIERS }
                    else -> i
                }
                else -> null
            }
            if (target != null && plainGap(target)) insertAt += words[target - 1].end
        }
        if (insertAt.isEmpty()) return s
        val sb = StringBuilder(s)
        for (pos in insertAt.descendingSet()) sb.insert(pos, ',')
        stats.commas += insertAt.size
        return sb.toString()
    }

    // ---------- предложения ----------

    private fun capitalizeSentences(s: String, capitalizeFirst: Boolean, stats: Stats): String {
        val chars = s.toCharArray()
        var atStart = capitalizeFirst
        var i = 0
        while (i < chars.size) {
            val c = chars[i]
            if (c.code in PLACEHOLDER_BASE until PLACEHOLDER_BASE + 2000) {
                atStart = false // ссылка или код: следующее слово продолжает предложение
                i++
                continue
            }
            if (c.isLetterOrDigit()) {
                if (atStart && c.isLetter() && c.isLowerCase()) {
                    chars[i] = c.uppercaseChar()
                    stats.capitals++
                }
                atStart = false
                // Конец предложения: . ! ? после слова, затем пробел (но не «т.е.», «рис.», «3.14», «...»).
                var j = i
                while (j < chars.size && (chars[j].isLetterOrDigit() || chars[j] == '-')) j++
                val word = String(chars, i, j - i)
                if (j < chars.size && chars[j] in ".!?") {
                    var k = j
                    while (k < chars.size && chars[k] in ".!?") k++
                    val punct = String(chars, j, k - j)
                    val isEllipsis = punct.startsWith("..")
                    val abbreviation = punct == "." && (word.lowercase() in ABBREVIATIONS || word.length == 1)
                    if (k < chars.size && chars[k] == ' ' && !isEllipsis && !abbreviation) atStart = true
                    i = k
                    continue
                }
                i = j
                continue
            }
            i++
        }
        return String(chars)
    }

    private fun addFinalPeriod(s: String, stats: Stats): String {
        val last = s.lastOrNull() ?: return s
        var wordCount = 0
        val m = WORD.matcher(s)
        while (m.find()) wordCount++
        if (wordCount < 3) return s // короткие строки чаще всего заголовки или подписи
        if (!(last.isLetterOrDigit() || last == ')' || last == '»' || last == '"')) return s
        stats.periods++
        return "$s."
    }

    // ---------- служебное ----------

    private fun replaceAll(pattern: Pattern, s: String, transform: (Matcher) -> String): String {
        val m = pattern.matcher(s)
        val sb = StringBuilder()
        var last = 0
        while (m.find()) {
            sb.append(s, last, m.start()).append(transform(m))
            last = m.end()
        }
        if (last == 0) return s
        sb.append(s, last, s.length)
        return sb.toString()
    }

    /**
     * Ссылки, адреса почты, `код` и [текст](ссылка) прячутся под заглушки, чтобы правила их не трогали.
     * Заглушка — символ из Private Use Area: не буква, не цифра и не знак препинания.
     */
    private class Masked(val text: String, private val parts: List<String>) {
        fun restore(s: String): String {
            if (parts.isEmpty()) return s
            val sb = StringBuilder()
            for (c in s) {
                val idx = c.code - PLACEHOLDER_BASE
                if (idx in parts.indices) sb.append(parts[idx]) else sb.append(c)
            }
            return sb.toString()
        }

        companion object {
            fun of(s: String): Masked {
                val parts = ArrayList<String>()
                val m = PROTECTED.matcher(s)
                val sb = StringBuilder()
                var last = 0
                while (m.find() && parts.size < 2000) {
                    sb.append(s, last, m.start()).append((PLACEHOLDER_BASE + parts.size).toChar())
                    parts += m.group()
                    last = m.end()
                }
                sb.append(s, last, s.length)
                return Masked(sb.toString(), parts)
            }
        }
    }

    private class Stats {
        val spellingFixes = LinkedHashMap<String, String>()
        var spacing = false
        var punctuationSpacing = false
        var commas = 0
        var capitals = 0
        var periods = 0
        var repeats = 0

        fun spelling(from: String, to: String) {
            if (from != to) spellingFixes.putIfAbsent(from, to)
        }

        fun describe(): List<String> = buildList {
            if (spellingFixes.isNotEmpty()) {
                val shown = spellingFixes.entries.take(MAX_SHOWN).joinToString(", ") { "${it.key} → ${it.value}" }
                val more = spellingFixes.size - MAX_SHOWN
                add("Орфография: $shown" + if (more > 0) " и ещё $more" else "")
            }
            if (commas > 0) add("Добавлено запятых: $commas")
            if (capitals > 0) add("Заглавные буквы в начале предложений: $capitals")
            if (periods > 0) add("Точки в конце предложений: $periods")
            if (repeats > 0) add("Убраны повторы слов: $repeats")
            if (punctuationSpacing) add("Пробелы вокруг знаков препинания")
            if (spacing) add("Лишние пробелы и пустые строки")
        }
    }

    // ---------- данные ----------

    private const val PLACEHOLDER_BASE = 0xE000
    private const val MAX_SHOWN = 6
    private const val L = "\\p{L}"

    /*
     * Классы символов задаются явно через свойства Unicode, без \\s, \\S, \\d, \\w и \\b.
     * На Android (движок ICU) эти сокращения и так учитывают Unicode, а на JVM — только ASCII,
     * если не задан флаг UNICODE_CHARACTER_CLASS. Этот флаг Android не поддерживает
     * (IllegalArgumentException при компиляции шаблона), поэтому он не используется,
     * а явные классы работают одинаково на устройстве и в JVM-тестах.
     */
    /** Пробельные символы: управляющие + все разделители Unicode (включая неразрывный пробел). */
    private const val WS_CHARS = "\\t\\n\\u000B\\f\\r\\p{Z}"
    private const val WS = "[$WS_CHARS]"
    private const val NON_WS = "[^$WS_CHARS]"
    private const val DIGIT = "\\p{Nd}"
    /** Символы слова (как \\w в Unicode-режиме) — для использования внутри [...]. */
    private const val WORD_CHARS = "\\p{L}\\p{M}\\p{Nd}\\p{Pc}"

    /** Флаги, которые поддерживает java.util.regex на Android (остальные дают исключение). */
    internal const val ANDROID_SAFE_FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or
        Pattern.MULTILINE or Pattern.DOTALL or Pattern.COMMENTS or Pattern.LITERAL or Pattern.UNIX_LINES

    /**
     * Регистронезависимые шаблоны — только там, где в них нет \\p{Lu}/\\p{Ll}:
     * с CASE_INSENSITIVE \\p{Lu} совпадает и со строчными буквами.
     * UNICODE_CASE нужен JVM для кириллицы; на Android регистр и так сравнивается по Unicode.
     */
    private fun p(regex: String, ignoreCase: Boolean = false): Pattern = Pattern.compile(
        regex,
        if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0,
    )

    private val FENCE = p("^$WS*```")
    private val HEADING = p("^$WS{0,3}#{1,6}$WS+")
    private val LIST = p("^$WS*(?:[-*+•]|$DIGIT{1,3}[.)])$WS+")
    private val QUOTE = p("^$WS*>$WS?")
    private val PROTECTED = p(
        "`[^`]*`|\\[[^\\]]*\\]\\([^)]*\\)|(?:https?://|www\\.)$NON_WS+|[$WORD_CHARS.+-]+@[$WORD_CHARS-]+\\.[$WORD_CHARS.-]+",
    )
    private val MULTI_SPACE = p("[ \\t\\u00A0]{2,}|\\t")
    private val WORD = p("$L+(?:-$L+)*")
    private val REPEAT = p("(?<![$L-])($L+)$WS+\\1(?![$L])", ignoreCase = true)
    private val SPACE_BEFORE_PUNCT = p("$WS+([,.;:!?…)»])")
    private val SPACE_AFTER_OPEN = p("([(«])$WS+")
    private val DOUBLE_COMMA = p(",(?:$WS*,)+")
    private val NO_SPACE_AFTER_COMMA = p("([,;])($L)")
    /** Точка между двумя русскими словами без пробела (не «т.е.»: с каждой стороны не меньше двух букв). */
    private val NO_SPACE_AFTER_STOP = p("(?<=[А-Яа-яЁё]{2})([.!?])(?=[А-Яа-яЁё]{2})")
    private val HYPHEN_AS_DASH = p("(?<=$L) [-–] (?=$L)")
    private val RELATIVE = p("котор(?:ый|ая|ое|ые|ого|ой|ую|ом|ых|ым|ыми|ому)", ignoreCase = true)

    /** Вводные слова в начале строки или после конца предложения, если за ними сразу идёт слово. */
    private val INTRODUCTORY = p(
        "(^|[.!?]$WS+)(например|во-первых|во-вторых|в-третьих|в-четвёртых|итак|таким образом|кроме того|" +
            "следовательно|конечно|безусловно|разумеется|к сожалению|к счастью|по-моему|во всяком случае|" +
            "вероятно|видимо)(?=$WS+(?!(?:ли|же)(?![$L]))$L)",
        ignoreCase = true,
    )

    /** «но», «а», «зато»: запятая перед ними почти всегда обязательна. */
    private val ADVERSATIVE = setOf("но", "а", "зато")
    private val NO_COMMA_BEFORE_CONJ = setOf("и", "или", "а", "но", "да", "ни", "не", "что", "как", "чем", "то", "либо")
    private val NO_COMMA_BEFORE_CHTOBY = NO_COMMA_BEFORE_CONJ +
        setOf("для", "того", "так", "затем", "лишь", "только", "чтобы", "с", "даже", "именно")
    private val NO_COMMA_BEFORE_SUBORD = NO_COMMA_BEFORE_CONJ +
        setOf("даже", "только", "лишь", "тогда", "именно", "особенно", "потому", "так", "вот", "уже", "ещё", "еще")

    /** Глаголы и слова, после которых «что» вводит придаточное: «известно, что…», «мы знаем, что…». */
    private val VERBS_BEFORE_CHTO = setOf(
        "знаю", "знаем", "знаете", "знает", "знают", "знать", "думаю", "думаем", "думаете", "думают",
        "считаю", "считаем", "считается", "считают", "видим", "видите", "видно", "понятно", "известно",
        "ясно", "очевидно", "оказалось", "оказывается", "говорит", "говорят", "говорил", "сказал", "сказала",
        "сказали", "заметим", "отметим", "заметьте", "помните", "помним", "понимаем", "понимаете", "понимаю",
        "предположим", "допустим", "получается", "утверждает", "утверждают", "доказано", "показано",
        "означает", "значит", "следует", "показывает", "показывают", "показал", "показали", "доказывает", "напомню", "вспомним", "запомните", "обратите", "учтите",
    )
    private val PREPOSITIONS = setOf(
        "в", "во", "на", "о", "об", "обо", "с", "со", "к", "ко", "по", "из", "от", "до", "для", "при", "за",
        "под", "над", "у", "без", "про", "через", "между", "перед", "после", "среди", "около",
    )

    /** «каждый из которых», «один из которых» — запятая ставится раньше, такие случаи не трогаем. */
    private val QUANTIFIERS = setOf(
        "каждый", "каждая", "каждое", "один", "одна", "одно", "многие", "некоторые", "часть", "большинство",
        "любой", "любая", "любое", "ни", "некоторых", "многих", "двое", "трое", "несколько",
    )

    /** Служебные слова, повтор которых подряд — почти всегда опечатка или оговорка. */
    private val REPEATABLE = setOf(
        "и", "в", "во", "на", "что", "это", "мы", "а", "но", "как", "с", "к", "по", "из", "у", "о", "же", "бы",
        "ли", "не", "то", "так", "вот", "the", "a", "and", "of", "to", "is",
    )

    /** Сокращения, после точки в которых предложение не заканчивается. */
    private val ABBREVIATIONS = setOf(
        "т", "е", "д", "п", "др", "пр", "см", "рис", "стр", "гл", "им", "г", "гг", "в", "вв", "ул", "напр",
        "табл", "ср", "тыс", "млн", "млрд", "руб", "коп", "сек", "мин", "ч", "кв", "доп", "англ", "лат", "проф",
        "доц", "акад", "е", "etc", "e", "g", "i", "vs", "fig", "eq",
    )

    /**
     * Словарь целых слов и сочетаний: только написания, которых нет в нормативном языке,
     * поэтому замена не может испортить правильный текст.
     */
    private val DICTIONARY: Map<String, String> = mapOf(
        // наречия и частицы, которые пишутся раздельно или через дефис
        "вообщем" to "в общем", "вобщем" to "в общем", "вобще" to "вообще", "впринципе" to "в принципе",
        "вкраце" to "вкратце", "в кратце" to "вкратце", "потомучто" to "потому что", "тоесть" to "то есть",
        "врядли" to "вряд ли", "незнаю" to "не знаю", "непонимаю" to "не понимаю", "немогу" to "не могу",
        "какбудто" to "как будто", "вродебы" to "вроде бы", "чтоли" to "что ли", "както" to "как-то",
        "кто-нибуть" to "кто-нибудь", "что-нибуть" to "что-нибудь", "когда-нибуть" to "когда-нибудь",
        "где-нибуть" to "где-нибудь", "как-нибуть" to "как-нибудь", "какой-нибуть" to "какой-нибудь",
        "чтонибудь" to "что-нибудь", "ктонибудь" to "кто-нибудь", "из за" to "из-за", "из под" to "из-под",
        "кое что" to "кое-что", "кое кто" to "кое-кто", "кое как" to "кое-как",
        "сдесь" to "здесь", "севодня" to "сегодня", "сиводня" to "сегодня", "сегодя" to "сегодня",
        "севоднящний" to "сегодняшний", "сегоднешний" to "сегодняшний", "сегоднешняя" to "сегодняшняя",
        "сегоднешнем" to "сегодняшнем", "сегоднешней" to "сегодняшней",
        "извените" to "извините", "извени" to "извини", "пожалуста" to "пожалуйста", "пожалуйсто" to "пожалуйста",
        "пожайлуста" to "пожалуйста", "спосибо" to "спасибо", "конешно" to "конечно", "канешно" to "конечно",
        "будте" to "будьте", "координально" to "кардинально", "чесно" to "честно", "чесный" to "честный",
        "чесная" to "честная", "чесное" to "честное", "щитать" to "считать", "щитаем" to "считаем",
        "щитаю" to "считаю", "щитает" to "считает", "щитаются" to "считаются",
        "зделать" to "сделать", "зделал" to "сделал", "зделали" to "сделали", "зделаем" to "сделаем",
        "зделано" to "сделано", "оптимезация" to "оптимизация", "интерфес" to "интерфейс",
        "интерфеса" to "интерфейса", "переменая" to "переменная", "переменые" to "переменные",
        "переменых" to "переменных", "даных" to "данных", "даные" to "данные", "даными" to "данными",
        "даным" to "данным", "данних" to "данных", "обучаеться" to "обучается", "являеться" to "является",
        "используеться" to "используется", "называеться" to "называется", "получаеться" to "получается",
        "считаеться" to "считается", "лекцыя" to "лекция",
        "презентацыя" to "презентация", "информацыя" to "информация", "функцыя" to "функция",
        "операцыя" to "операция", "станцыя" to "станция", "позицыя" to "позиция",
    )

    /** Правила по основам: ошибка в корне повторяется во всех формах слова. */
    private val STEM_RULES: List<Pair<Pattern, String>> = listOf(
        p("^програм(?!м)") to "программ",
        p("^грамат") to "граммат",
        p("^колекц") to "коллекц",
        p("^комиси(?=[яиюей])") to "комисси",
        p("^алгаритм") to "алгоритм",
        p("^алгоритьм") to "алгоритм",
        p("^инфармац") to "информац",
        p("^(?:компютер|кампьютер|компьтер|кампютер)") to "компьютер",
        p("^эксперемент") to "эксперимент",
        p("^приемуществ") to "преимуществ",
        p("^привелег") to "привилег",
        p("^прецендент") to "прецедент",
        p("^инциндент") to "инцидент",
        p("^агенств") to "агентств",
        p("^учавств") to "участв",
        p("^расчит") to "рассчит",
        p("^чуств") to "чувств",
        p("^здраств") to "здравств",
        p("^лесниц") to "лестниц",
        p("^празн") to "праздн",
        p("^извесн") to "известн",
        p("^(об|под|раз|из|с|от|над|пред|меж)ь([еёюя])") to "$1ъ$2",
        p("^дискуси") to "дискусси",
        p("^класиф") to "классиф",
        p("^профес(?!с)") to "професс",
        p("^проффес") to "професс",
        p("^оффиц") to "офиц",
        p("^аттриб") to "атриб",
        p("^паралел") to "параллел",
        p("^ассоцеац") to "ассоциац",
        p("^интелект") to "интеллект",
        p("^выйгр") to "выигр",
    )

    /** Правильные слова, которые формально подходят под правила основ. */
    private val STEM_EXCEPTIONS = setOf("сьерра", "сьюзен", "подьячий")

    /** Регулярка словарных ключей, длинные — первыми (чтобы «из за» не перекрывалось короче). */
    private val PHRASES: Pattern = run {
        val keys = DICTIONARY.keys.sortedByDescending { it.length }
            .joinToString("|") { Pattern.quote(it).replace(" ", "\\E$WS+\\Q") }
        p("(?<![$L-])(?:$keys)(?![$L]|-$L)", ignoreCase = true)
    }
}
