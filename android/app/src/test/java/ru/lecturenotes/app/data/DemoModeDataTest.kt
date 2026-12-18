package ru.lecturenotes.app.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import ru.lecturenotes.app.ai.AiKeysRepository
import ru.lecturenotes.app.auth.TokenStore
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.processing.AiProcessor
import ru.lecturenotes.app.processing.CorrectionSource
import ru.lecturenotes.app.processing.DemoTranscriber
import java.io.File

/**
 * Демо-режим на уровне данных (Room в памяти, Robolectric, без сети и сервера):
 * раздельные пространства, CRUD, коррекция с предпросмотром, восстановление после сбоя, миграция.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [34])
// TLS-провайдер Conscrypt тестам не нужен (сети нет), а его нативной библиотеки нет для части платформ.
@ConscryptMode(ConscryptMode.Mode.OFF)
class DemoModeDataTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var media: MediaStorage
    private lateinit var repo: LectureRepository
    private lateinit var scope: CoroutineScope
    private lateinit var processor: AiProcessor

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        media = MediaStorage(context)
        repo = LectureRepository(db, media)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Адрес сервера заведомо недоступен: локальные сценарии не должны к нему обращаться.
        val tokens = TokenStore(context)
        processor = AiProcessor(context, repo, SettingsRepository(context), ApiClient(tokens), AiKeysRepository(context), scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun guestAndAccountLecturesAreSeparate() = runBlocking {
        val acc = repo.createLecture("Лекция аккаунта", "")
        val guest = repo.createLecture("Лекция демо", "", Workspace.GUEST)

        assertEquals(listOf(acc), repo.observeLectures(Workspace.ACCOUNT).first().map { it.id })
        assertEquals(listOf(guest), repo.observeLectures(Workspace.GUEST).first().map { it.id })
        assertTrue(repo.isGuestLecture(guest))
        assertFalse(repo.isGuestLecture(acc))

        // Удаление аккаунта стирает только его конспекты.
        repo.wipeWorkspace(Workspace.ACCOUNT)
        assertTrue(repo.observeLectures(Workspace.ACCOUNT).first().isEmpty())
        assertEquals(listOf(guest), repo.observeLectures(Workspace.GUEST).first().map { it.id })
    }

    @Test
    fun guestCrudPersistsBlocks() = runBlocking {
        val id = repo.createLecture("Базы данных", "", Workspace.GUEST)
        val t = repo.addText(id, "первый текст")
        repo.addVideoLink(id, "https://example.com/v", "видео")
        val img = File(media.newImageFile(id).path).apply { writeBytes(ByteArray(10) { 1 }) }
        val imgBlock = repo.addMedia(id, img, BlockType.IMAGE)

        repo.getBlock(t)!!.let { repo.updateBlock(it.copy(text = "исправленный текст")) }
        assertEquals("исправленный текст", repo.getBlock(t)!!.text)
        assertEquals(3, repo.getBlocks(id).size)

        // Удаление медиаблока удаляет и файл (без «сирот»).
        repo.deleteBlock(repo.getBlock(imgBlock)!!)
        assertFalse(img.exists())
        assertEquals(2, repo.getBlocks(id).size)

        // Удаление лекции удаляет её блоки и папку с медиа.
        repo.deleteLecture(id)
        assertTrue(repo.getBlocks(id).isEmpty())
        assertFalse(media.lectureDir(id).exists())
    }

    @Test
    fun localCorrectionPreviewDoesNotChangeTextUntilApplied() = runBlocking {
        val id = repo.createLecture("Демо", "", Workspace.GUEST)
        val original = "севодня мы изучали базы даных индекс ускоряет поиск но занимает дополнительное место"
        val blockId = repo.addText(id, original)

        val preview = processor.previewCorrection(blockId)
        assertEquals(CorrectionSource.LOCAL_DEMO, preview.source)
        assertTrue(preview.hasChanges)
        assertTrue(preview.changes.isNotEmpty())
        // Предпросмотр ничего не записывает — «Отклонить» просто закрывает окно.
        assertEquals(original, repo.getBlock(blockId)!!.text)
        assertEquals(BlockStatus.READY, repo.getBlock(blockId)!!.status)

        // «Применить» сохраняет результат, исходник остаётся в rawText.
        assertTrue(processor.applyCorrection(preview))
        val applied = repo.getBlock(blockId)!!
        assertEquals(preview.corrected, applied.text)
        assertEquals(original, applied.rawText)

        // Повторная коррекция не теряет самый первый исходник.
        repo.updateBlock(applied.copy(text = applied.text + " ещё текст без точки тут"))
        val second = processor.previewCorrection(blockId)
        assertTrue(processor.applyCorrection(second))
        assertEquals(original, repo.getBlock(blockId)!!.rawText)
    }

    @Test
    fun staleCorrectionIsNotApplied() = runBlocking {
        val id = repo.createLecture("Демо", "", Workspace.GUEST)
        val blockId = repo.addText(id, "севодня было интересно на лекции")
        val preview = processor.previewCorrection(blockId)
        // Пока окно открыто, текст отредактировали — исправление не должно затереть правку.
        repo.getBlock(blockId)!!.let { repo.updateBlock(it.copy(text = "новый текст пользователя")) }
        assertFalse(processor.applyCorrection(preview))
        assertEquals("новый текст пользователя", repo.getBlock(blockId)!!.text)
    }

    @Test
    fun emptyAndCleanTextAreHandled() = runBlocking {
        val id = repo.createLecture("Демо", "", Workspace.GUEST)
        val empty = repo.addText(id, "   ")
        val error = runCatching { processor.previewCorrection(empty) }.exceptionOrNull()
        assertTrue(error is AiProcessor.NothingToCorrect)
        assertEquals("   ", repo.getBlock(empty)!!.text)

        val clean = repo.addText(id, "Индекс ускоряет поиск, но занимает место.")
        assertFalse(processor.previewCorrection(clean).hasChanges)
    }

    @Test
    fun accountLectureCorrectionFailsSafelyWhenServerIsUnavailable() = runBlocking {
        val id = repo.createLecture("Аккаунт", "")
        val text = "севодня было интересно на лекции"
        val blockId = repo.addText(id, text)
        // Сессии нет, сервер не запущен — ошибка, но текст на месте и статус не «завис».
        val error = runCatching { processor.previewCorrection(blockId) }.exceptionOrNull()
        assertTrue(error != null && error !is AiProcessor.NothingToCorrect)
        assertEquals(text, repo.getBlock(blockId)!!.text)
        assertEquals(BlockStatus.READY, repo.getBlock(blockId)!!.status)
        // Запасной путь — локальная имитация.
        val local = processor.previewCorrection(blockId, forceLocal = true)
        assertEquals(CorrectionSource.LOCAL_DEMO, local.source)
        assertTrue(local.hasChanges)
    }

    @Test
    fun stuckTextBlocksAreReleasedOnStartupButAudioFragmentsAreNot() = runBlocking {
        val id = repo.createLecture("Аккаунт", "")
        val stuck = repo.addText(id, "текст, который исправлялся при закрытии")
        repo.getBlock(stuck)!!.let { repo.updateBlock(it.copy(status = BlockStatus.PROCESSING)) }
        val audio = repo.addBlock(
            BlockEntity(
                lectureId = id, position = 10.0, type = BlockType.TEXT, text = "",
                audioPath = "/nonexistent.m4a", status = BlockStatus.PROCESSING,
            ),
        )

        assertEquals(1, repo.recoverInterruptedCorrections())
        assertEquals(BlockStatus.READY, repo.getBlock(stuck)!!.status)
        assertEquals("текст, который исправлялся при закрытии", repo.getBlock(stuck)!!.text)
        assertEquals(BlockStatus.PROCESSING, repo.getBlock(audio)!!.status)
        // Повторный запуск ничего не меняет.
        assertEquals(0, repo.recoverInterruptedCorrections())
    }

    @Test
    fun guestRecordingIsTranscribedLocallyAsDemoTextAndAudioIsKept() = runBlocking {
        val id = repo.createLecture("Демо", "", Workspace.GUEST)
        val file = media.newAudioFile(id).apply { writeBytes(ByteArray(4096) { 7 }) }
        val blockId = repo.addBlock(
            BlockEntity(
                lectureId = id, position = 1.0, type = BlockType.TEXT, text = "",
                audioPath = file.path, status = BlockStatus.PROCESSING,
            ),
        )
        processor.enqueueAudio(blockId)
        waitUntil { repo.getBlock(blockId)!!.status == BlockStatus.READY }

        val block = repo.getBlock(blockId)!!
        assertEquals(DemoTranscriber.sampleFor(0), block.text)
        assertEquals(file.path, block.audioPath)
        assertTrue(file.exists())
    }

    @Test
    fun guestRecordingWithMissingAudioBecomesErrorNotStuck() = runBlocking {
        val id = repo.createLecture("Демо", "", Workspace.GUEST)
        val blockId = repo.addBlock(
            BlockEntity(
                lectureId = id, position = 1.0, type = BlockType.TEXT, text = "",
                audioPath = File(context.cacheDir, "missing.m4a").path, status = BlockStatus.PROCESSING,
            ),
        )
        processor.enqueueAudio(blockId)
        waitUntil { repo.getBlock(blockId)!!.status == BlockStatus.ERROR }
        assertNotEquals(null, repo.getBlock(blockId)!!.error)
    }

    @Test
    fun migrationFrom1To2KeepsLecturesInAccountWorkspace() = runBlocking {
        // База версии 1 — ровно по экспортированной схеме app/schemas/.../1.json.
        val name = "migration-test.db"
        context.deleteDatabase(name)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null).use { v1 ->
            V1_SCHEMA.forEach(v1::execSQL)
            v1.execSQL("INSERT INTO lectures (id, title, subject, createdAt, updatedAt) VALUES (1, 'Старая', '', 0, 0)")
            v1.version = 1
        }
        // Room проверяет итоговую схему после миграции и падает при расхождении.
        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val lecture = migrated.lectureDao().getLecture(1)!!
            assertEquals("Старая", lecture.title)
            assertEquals(Workspace.ACCOUNT, lecture.workspace)
            assertEquals(listOf(1L), migrated.lectureDao().lectureIds(Workspace.ACCOUNT))
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun exampleLectureIsCreatedAsNewLectureOnly() = runBlocking {
        val existing = repo.createLecture("Моя лекция", "", Workspace.GUEST)
        val mine = repo.addText(existing, "мой текст")

        val example = DemoContent(repo, media).create(Workspace.GUEST)

        assertNotEquals(existing, example)
        assertEquals(listOf(mine), repo.getBlocks(existing).map { it.id })
        val blocks = repo.getBlocks(example)
        assertTrue(repo.getLecture(example)!!.title.startsWith("Пример"))
        assertTrue(blocks.any { it.type == BlockType.TEXT && it.rawText != null })
        assertTrue(blocks.count { it.type == BlockType.TEXT } >= 3)
        assertNull(repo.getLecture(example)!!.takeIf { it.workspace != Workspace.GUEST })
    }

    private suspend fun waitUntil(timeoutMs: Long = 5000, condition: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "Условие не выполнилось за $timeoutMs мс" }
            delay(50)
        }
    }

    private companion object {
        /** Схема версии 1 (из app/schemas/ru.lecturenotes.app.data.AppDatabase/1.json). */
        val V1_SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `lectures` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `subject` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `blocks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `lectureId` INTEGER NOT NULL, `position` REAL NOT NULL, `type` TEXT NOT NULL, `text` TEXT NOT NULL, `rawText` TEXT, `mediaPath` TEXT, `audioPath` TEXT, `caption` TEXT NOT NULL, `status` TEXT NOT NULL, `error` TEXT, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`lectureId`) REFERENCES `lectures`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_blocks_lectureId` ON `blocks` (`lectureId`)",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '691ad85cd327340b6dac3b2b908605de')",
        )
    }
}
