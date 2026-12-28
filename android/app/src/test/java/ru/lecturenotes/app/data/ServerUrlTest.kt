package ru.lecturenotes.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.lecturenotes.app.BuildConfig

class ServerUrlTest {

    private fun normalize(url: String) = SettingsRepository.normalizeUrl(url)

    @Test
    fun addsSchemeAndTrailingSlash() {
        assertEquals("http://192.168.0.162:8000/", normalize("  192.168.0.162:8000 "))
        assertEquals("http://10.0.2.2:8000/", normalize("http://10.0.2.2:8000"))
        assertEquals("https://example.com/api/", normalize("HTTPS://example.com/api"))
        assertEquals("http://localhost:8000/", normalize("localhost:8000"))
        assertEquals(BuildConfig.API_BASE_URL, normalize("   "))
    }

    @Test
    fun rejectsAddressesThatCannotBeRequested() {
        listOf(
            "ftp://192.168.0.162",
            "http://",
            "http:/192.168.0.162:8000",
            "http//192.168.0.162:8000",
            "192.168.0.162:99999",
            "192.168.0.162:80a0",
            "192.168.0.999:8000",
            "192.168.0.162.8000",
            "192.168.0:8000",
            "192.168.0.162 :8000",
            "http://сервер лекций",
            "http://host:8000?x=1",
            "http://user:secret@host:8000",
        ).forEach { url ->
            assertThrows(url, InvalidServerUrl::class.java) { normalize(url) }
        }
    }
}
