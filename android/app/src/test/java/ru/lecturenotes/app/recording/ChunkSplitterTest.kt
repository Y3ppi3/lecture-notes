package ru.lecturenotes.app.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class ChunkSplitterTest {

    private val step = 200L
    private val speech = 12_000
    private val silence = 150

    /** Возвращает, на какой миллисекунде фрагмент был бы закрыт. */
    private fun splitAt(amplitude: (Long) -> Int): Long {
        val splitter = ChunkSplitter()
        var t = 0L
        do t += step while (!splitter.shouldSplit(t, step, amplitude(t)))
        return t
    }

    @Test
    fun cutsAtFirstPauseAfterSoftLimit() {
        val at = splitAt { if (it in 17_000..18_000) silence else speech }
        assertEquals(17_200L, at)
    }

    @Test
    fun earlierPausesAreIgnored() {
        val at = splitAt { if (it % 3_000 < 1_000 && it < 14_000) silence else speech }
        assertEquals(ChunkSplitter.MAX_CHUNK_MS, at)
    }

    @Test
    fun continuousSpeechIsCutAtHardLimit() {
        assertEquals(ChunkSplitter.MAX_CHUNK_MS, splitAt { speech })
    }

    @Test
    fun singleQuietSampleIsNotAPause() {
        assertEquals(ChunkSplitter.MAX_CHUNK_MS, splitAt { if (it == 16_000L) silence else speech })
    }
}
