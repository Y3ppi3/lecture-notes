package ru.lecturenotes.app.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.lecturenotes.app.processing.LocalTextCorrector
import java.io.File

/**
 * Пример лекции для показа. Создаётся **только по кнопке** и всегда новой лекцией:
 * существующие конспекты не меняются, создавать лекции с нуля можно как обычно.
 *
 * Содержимое: текст с типичными ошибками (для ИИ-коррекции), уже исправленный фрагмент
 * с сохранённым исходником (для «Исходный текст»), и слайд, нарисованный программно
 * (сторонние изображения не используются). Видео в пример не входит — его добавляют на показе.
 */
class DemoContent(private val repo: LectureRepository, private val media: MediaStorage) {

    suspend fun create(workspace: String): Long {
        val id = repo.createLecture(TITLE, SUBJECT, workspace)
        repo.addText(id, WITH_ERRORS_1)

        val slide = withContext(Dispatchers.IO) { drawSlide(media.newImageFile(id)) }
        if (slide != null) {
            val blockId = repo.addMedia(id, slide, BlockType.IMAGE)
            repo.getBlock(blockId)?.let { repo.updateBlock(it.copy(caption = "Слайд: как устроен индекс (пример)")) }
        }

        // Уже исправленный фрагмент: исходный вариант сохранён, его можно открыть через «Исходный текст».
        // Если локальный корректор недоступен, пример всё равно создаётся (фрагмент — без исправления).
        val corrected = runCatching { LocalTextCorrector.correct(WITH_ERRORS_2).text }.getOrNull()
        val textId = repo.addText(id, corrected ?: WITH_ERRORS_2)
        if (corrected != null && corrected != WITH_ERRORS_2) {
            repo.getBlock(textId)?.let { repo.updateBlock(it.copy(rawText = WITH_ERRORS_2)) }
        }

        repo.addText(id, WITH_ERRORS_3)
        return id
    }

    /** Простой «слайд» 1280×720: заголовок, тезисы и схема дерева. Возвращает null при ошибке. */
    private fun drawSlide(file: File): File? = runCatching {
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val accent = Color.rgb(58, 71, 194)
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = 56f; isFakeBoldText = true }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 40, 40); textSize = 34f }
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 4f }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 233, 250) }

        c.drawRect(0f, 0f, 1280f, 14f, Paint().apply { color = accent })
        c.drawText("Индексы в базах данных", 64f, 110f, title)
        val bullets = listOf(
            "• Индекс — упорядоченная структура ключей",
            "• Поиск: O(log n) вместо полного просмотра",
            "• Цена: место на диске и медленнее вставка",
            "• Чаще всего — B-дерево",
        )
        bullets.forEachIndexed { i, s -> c.drawText(s, 64f, 200f + i * 64f, text) }

        // Схема B-дерева: корень и три листа.
        fun node(cx: Float, cy: Float, label: String) {
            val r = RectF(cx - 90f, cy - 36f, cx + 90f, cy + 36f)
            c.drawRoundRect(r, 14f, 14f, fill)
            c.drawRoundRect(r, 14f, 14f, box)
            c.drawText(label, cx - text.measureText(label) / 2, cy + 12f, text)
        }
        val root = 1000f to 230f
        val leaves = listOf(820f to 470f, 1000f to 470f, 1180f to 470f)
        leaves.forEach { (x, y) -> c.drawLine(root.first, root.second + 36f, x, y - 36f, box) }
        node(root.first, root.second, "40 | 80")
        listOf("10 20", "50 60", "90 99").zip(leaves).forEach { (l, p) -> node(p.first, p.second, l) }
        c.drawText("Пример слайда, сгенерирован приложением", 64f, 680f, text.apply { textSize = 24f; color = Color.GRAY })

        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        file
    }.getOrElse {
        file.delete()
        null
    }

    companion object {
        const val TITLE = "Пример: индексы в базах данных"
        const val SUBJECT = "Демонстрация"

        const val WITH_ERRORS_1 =
            "севодня мы изучали базы даных  индекс ускоряет поиск но занимает дополнительное место"
        const val WITH_ERRORS_2 =
            "например индекс в котором хранятся ключи позволяет найти запись быстрее ,чем полный просмотр таблицы"
        const val WITH_ERRORS_3 =
            "вообщем индекс нужен когда таблица большая а запросы по ключу частые. " +
                "для маленьких таблиц эксперемент показывает что выйгрыш незаметен"
    }
}
