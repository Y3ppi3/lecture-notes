package ru.lecturenotes.app.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.lecturenotes.app.auth.AppModeStore
import ru.lecturenotes.app.data.Workspace

class WordDiffAndModeTest {

    @Test
    fun `changed words are highlighted in corrected text`() {
        val original = "севодня мы изучали базы даных"
        val corrected = "Сегодня мы изучали базы данных."
        val changed = WordDiff.changedRanges(original, corrected).map { corrected.substring(it.first, it.last + 1) }
        assertEquals(listOf("Сегодня", "данных."), changed)
    }

    @Test
    fun `identical text has no highlights`() {
        assertTrue(WordDiff.changedRanges("Текст без ошибок.", "Текст без ошибок.").isEmpty())
    }

    @Test
    fun `account session wins over guest flag, no session and no guest means login screen`() {
        assertEquals(Workspace.ACCOUNT, AppModeStore.resolve(hasSession = true, guest = true))
        assertEquals(Workspace.ACCOUNT, AppModeStore.resolve(hasSession = true, guest = false))
        assertEquals(Workspace.GUEST, AppModeStore.resolve(hasSession = false, guest = true))
        assertNull(AppModeStore.resolve(hasSession = false, guest = false))
    }

    @Test
    fun `demo transcripts rotate and contain errors for the correction demo`() {
        val first = DemoTranscriber.sampleFor(0)
        assertEquals(first, DemoTranscriber.sampleFor(5))
        assertTrue(DemoTranscriber.sampleFor(1) != first)
        assertTrue(LocalTextCorrector.correct(first).changed)
    }
}
