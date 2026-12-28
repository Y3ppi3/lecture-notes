package ru.lecturenotes.app.data

import android.net.Uri

/**
 * Ссылка на лекцию для других приложений: lecturenotes://lecture/6?created=1798440654544.
 * Лекции хранятся только на телефоне, а номера на разных телефонах повторяются,
 * поэтому в ссылке есть время создания: чужая лекция с тем же номером не откроется.
 */
data class LectureLink(val id: Long, val createdAt: Long) {

    override fun toString() = "$SCHEME://$HOST/$id?$CREATED=$createdAt"

    fun matches(lecture: LectureEntity?, workspace: String): Boolean =
        lecture != null && lecture.id == id && lecture.createdAt == createdAt && lecture.workspace == workspace

    companion object {
        private const val SCHEME = "lecturenotes"
        private const val HOST = "lecture"
        private const val CREATED = "created"

        fun of(lecture: LectureEntity) = LectureLink(lecture.id, lecture.createdAt)

        fun parse(uri: Uri?): LectureLink? {
            if (uri?.scheme != SCHEME || uri.host != HOST) return null
            val id = uri.lastPathSegment?.toLongOrNull() ?: return null
            val created = uri.getQueryParameter(CREATED)?.toLongOrNull() ?: return null
            return LectureLink(id, created)
        }
    }
}
