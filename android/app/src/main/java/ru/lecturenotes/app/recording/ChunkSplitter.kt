package ru.lecturenotes.app.recording

/**
 * Где закрыть фрагмент записи. Короткие фрагменты быстрее превращаются в текст, но при смене
 * файла MediaRecorder теряет долю секунды звука, поэтому после [softMs] режем на первой паузе
 * в речи, а без паузы — принудительно на [maxMs].
 */
class ChunkSplitter(
    private val softMs: Long = SOFT_CHUNK_MS,
    private val maxMs: Long = MAX_CHUNK_MS,
) {
    private var peak = 0
    private var quietMs = 0L

    fun reset() {
        peak = 0
        quietMs = 0L
    }

    /** Вызывается по таймеру: [amplitude] — максимум за прошедшие [deltaMs] (0..32767). */
    fun shouldSplit(chunkMs: Long, deltaMs: Long, amplitude: Int): Boolean {
        peak = maxOf(peak, amplitude)
        // Порог относительный: у тихого микрофона и пауза, и речь тише.
        val quiet = amplitude <= maxOf(QUIET_FLOOR, peak / 8)
        quietMs = if (quiet) quietMs + deltaMs else 0L
        return chunkMs >= maxMs || (chunkMs >= softMs && quietMs >= PAUSE_MS)
    }

    companion object {
        const val SOFT_CHUNK_MS = 15_000L
        const val MAX_CHUNK_MS = 25_000L
        private const val PAUSE_MS = 400L
        private const val QUIET_FLOOR = 900
    }
}
