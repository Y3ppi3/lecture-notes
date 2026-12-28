package ru.lecturenotes.app.ui

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import ru.lecturenotes.app.LectureNotesApp
import ru.lecturenotes.app.MainActivity
import ru.lecturenotes.app.auth.Session
import ru.lecturenotes.app.auth.TokenStore
import ru.lecturenotes.app.data.SettingsRepository
import ru.lecturenotes.app.ui.auth.AuthViewModel
import java.util.concurrent.TimeUnit

/** Настройка адреса сервера на экране входа: проверка, сохранение и запросы на новый адрес. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@ConscryptMode(ConscryptMode.Mode.OFF)
class ServerSettingsTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val container get() = (rule.activity.application as LectureNotesApp).container
    private val first = MockWebServer()
    private val second = MockWebServer()

    private val MockWebServer.address get() = "http://127.0.0.1:$port/"
    private fun savedUrl() = runBlocking { container.settings.current().serverUrl }
    private fun viewModel() = AuthViewModel(container.auth, container.mode, container.settings, container.api)

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Не дождались" }
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    private fun health() = MockResponse().setBody("""{"status":"ok"}""")

    @Before
    fun setUp() {
        first.start()
        second.start()
        runBlocking {
            container.mode.setGuest(false)
            container.settings.saveServerUrl(first.address)
        }
    }

    @After
    fun tearDown() {
        runBlocking { container.settings.saveServerUrl("") }
        first.shutdown()
        second.shutdown()
    }

    @Test
    fun buttonIsShownForBothLoginAndRegistration() {
        fun waitFor(text: String) = rule.waitUntil(10_000) {
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        waitFor("Настроить сервер")
        rule.onNodeWithText("Нет аккаунта? Зарегистрироваться").performScrollTo().performClick()
        waitFor("Создать аккаунт")
        rule.onNodeWithText("Настроить сервер").assertExists()
    }

    @Test
    fun checkUsesTheTypedAddressAndSaveRedirectsLoginAndRegistration() {
        val vm = viewModel()
        vm.openServerDialog()
        await { vm.serverDialog != null }
        assertEquals(first.address, vm.serverDialog!!.url)

        second.enqueue(health())
        vm.editServerUrl("127.0.0.1:${second.port}")
        vm.checkServer()
        await { vm.serverDialog?.result != null }
        assertEquals("Сервер доступен", vm.serverDialog!!.result!!.message)
        assertEquals("/api/health", second.takeRequest().path)
        assertEquals("проверка ещё не сохраняет адрес", first.address, savedUrl())

        vm.saveServerUrl()
        await { vm.serverDialog == null }
        assertEquals(second.address, savedUrl())

        listOf(false to "/api/auth/login", true to "/api/auth/register").forEach { (register, path) ->
            second.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"нет"}"""))
            vm.submit(register, "user@example.com", "correct-horse-1")
            await { !vm.busy }
            assertEquals(path, second.takeRequest(5, TimeUnit.SECONDS)!!.path)
        }
        assertEquals(0, first.requestCount)
    }

    @Test
    fun invalidAddressIsExplainedAndTheSavedOneStays() {
        val vm = viewModel()
        vm.openServerDialog()
        await { vm.serverDialog != null }

        listOf("ftp://example.com", "192.168.0.162.8000", "").forEach { url ->
            vm.editServerUrl(url)
            vm.saveServerUrl()
            await { vm.serverDialog?.result != null }
            assertFalse(vm.serverDialog!!.result!!.ok)
            vm.editServerUrl(url)
            assertNull("правка стирает прежний результат", vm.serverDialog!!.result)
            vm.checkServer()
            await { vm.serverDialog?.result != null }
            assertFalse(vm.serverDialog!!.result!!.ok)
        }
        assertEquals(first.address, savedUrl())
    }

    @Test
    fun otherSettingsSurviveServerChange() = runBlocking {
        val before = container.settings.current().copy(language = "de", autoCorrect = false)
        container.settings.save(before)
        container.settings.saveServerUrl(second.address)
        assertEquals(before.copy(serverUrl = second.address), container.settings.current())
        container.settings.save(before.copy(language = "ru", autoCorrect = true))
    }

    @Test
    fun healthFailuresAreNamed() = runBlocking {
        suspend fun check(response: MockResponse) =
            response.let { first.enqueue(it); container.api.checkServer(first.address) }

        val badHost = check(MockResponse().setResponseCode(400).setBody("Invalid host header"))
        assertTrue(badHost.message, "ALLOWED_HOSTS" in badHost.message)
        listOf(
            MockResponse().setResponseCode(404),
            MockResponse().setBody("<html>router</html>"),
            MockResponse().setBody("""{"status":"starting"}"""),
        ).forEach { assertEquals("По этому адресу отвечает не сервер лекций", check(it).message) }

        second.shutdown()
        val down = container.api.checkServer(second.address)
        assertFalse(down.ok)
        assertTrue(down.message, down.message.startsWith("Нет связи с сервером"))
    }

    @Test
    fun healthCheckSendsNoAccessToken() = runBlocking {
        // Ключа Android Keystore в Robolectric нет, поэтому сессию кладём в память напрямую.
        fun <T> state(name: String): MutableStateFlow<T> {
            val field = TokenStore::class.java.getDeclaredField(name).apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            return field.get(container.tokens) as MutableStateFlow<T>
        }
        state<Boolean>("_loaded").value = true
        state<Session?>("_session").value = Session("access-token", "refresh-token", "user@example.com")
        try {
            first.enqueue(MockResponse().setBody("""{"id":"1","email":"user@example.com"}"""))
            container.api.get(first.address).lecture.me()
            assertEquals("Bearer access-token", first.takeRequest().getHeader("Authorization"))

            first.enqueue(health())
            assertTrue(container.api.checkServer(first.address).ok)
            assertNull(first.takeRequest().getHeader("Authorization"))
        } finally {
            state<Session?>("_session").value = null
        }
        assertEquals(SettingsRepository.normalizeUrl(first.address), savedUrl())
    }
}
