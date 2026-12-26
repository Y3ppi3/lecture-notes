package ru.lecturenotes.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "lectures")
data class LectureEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val subject: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** Чьи это конспекты: аккаунта ([Workspace.ACCOUNT]) или демо-режима без входа ([Workspace.GUEST]). */
    @ColumnInfo(defaultValue = Workspace.ACCOUNT) val workspace: String = Workspace.ACCOUNT,
) {
    val isGuest: Boolean get() = workspace == Workspace.GUEST
}

/**
 * Пространства конспектов. Конспекты демо-режима и аккаунта хранятся в одной базе,
 * но показываются раздельно и никогда не смешиваются и не удаляются друг за друга.
 */
object Workspace {
    const val ACCOUNT = "account"
    const val GUEST = "guest"
}

/** Тип блока в тексте лекции. */
enum class BlockType {
    /** Текст: расшифровка аудиофрагмента или набранный вручную. */
    TEXT,

    /** Фото слайда / доски. */
    IMAGE,

    /** Видеофайл, снятый на телефон или выбранный из галереи. */
    VIDEO,

    /** Ссылка на видео в интернете (YouTube, RuTube, ...). */
    VIDEO_LINK,
}

enum class BlockStatus {
    READY,

    /** Аудиофрагмент сейчас записывается. */
    RECORDING,

    /** Фрагмент записан и ждёт отправки: очереди, сети или сервера (причина — в [BlockEntity.error]). */
    QUEUED,

    /** Аудио отправлено на распознавание и ИИ-коррекцию. */
    PROCESSING,

    /** Ошибка обработки — можно повторить. */
    ERROR,
}

/**
 * Блок содержимого лекции. Блоки сортируются по [position].
 * Для новых блоков position = время создания, поэтому фото, снятое во время записи,
 * встаёт ровно между фрагментами речи «до» и «после» снимка.
 */
@Entity(
    tableName = "blocks",
    foreignKeys = [
        ForeignKey(
            entity = LectureEntity::class,
            parentColumns = ["id"],
            childColumns = ["lectureId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("lectureId")],
)
data class BlockEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val lectureId: Long,
    val position: Double,
    val type: BlockType,
    /** Текст блока (для TEXT) или URL (для VIDEO_LINK). */
    val text: String = "",
    /** Исходная расшифровка / текст до ИИ-коррекции — чтобы можно было откатить. */
    val rawText: String? = null,
    /** Абсолютный путь к фото/видео во внутреннем хранилище приложения. */
    val mediaPath: String? = null,
    /** Путь к аудиофрагменту, из которого получен текст. */
    val audioPath: String? = null,
    val caption: String = "",
    val status: BlockStatus = BlockStatus.READY,
    /** Причина ошибки или ожидания; у готового блока — почему не выполнилась ИИ-обработка. */
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)
