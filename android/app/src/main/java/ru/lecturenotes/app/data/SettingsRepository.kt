package ru.lecturenotes.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ru.lecturenotes.app.BuildConfig

private val Context.dataStore by preferencesDataStore(name = "settings")

data class AppSettings(
    /** Адрес сервера. В релизе всегда BuildConfig.API_BASE_URL. */
    val serverUrl: String = BuildConfig.API_BASE_URL,
    val language: String = "ru",
    /** Включать ИИ-коррекцию сразу после распознавания. */
    val autoCorrect: Boolean = true,
)

/** Введённый адрес сервера использовать нельзя. Сообщение показывается пользователю. */
class InvalidServerUrl :
    IllegalArgumentException("Неверный адрес сервера. Нужен вид http://<IP компьютера>:8000 или https://домен")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val serverUrl = stringPreferencesKey("server_url")
        val language = stringPreferencesKey("language")
        val autoCorrect = booleanPreferencesKey("auto_correct")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            serverUrl = p[Keys.serverUrl]?.takeIf { BuildConfig.ALLOW_SERVER_OVERRIDE } ?: BuildConfig.API_BASE_URL,
            language = p[Keys.language] ?: "ru",
            autoCorrect = p[Keys.autoCorrect] ?: true,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    /** @throws InvalidServerUrl — тогда не сохраняется ничего. */
    suspend fun save(s: AppSettings) {
        val serverUrl = if (BuildConfig.ALLOW_SERVER_OVERRIDE) normalizeUrl(s.serverUrl) else null
        context.dataStore.edit { p ->
            if (serverUrl != null) p[Keys.serverUrl] = serverUrl
            p[Keys.language] = normalizeLanguage(s.language)
            p[Keys.autoCorrect] = s.autoCorrect
        }
    }

    /**
     * Меняет только адрес сервера (экран входа). В релизе адрес задаётся сборкой и не меняется.
     *
     * @throws InvalidServerUrl — тогда остаётся прежний адрес.
     */
    suspend fun saveServerUrl(url: String) {
        if (!BuildConfig.ALLOW_SERVER_OVERRIDE) return
        val serverUrl = normalizeUrl(url)
        context.dataStore.edit { it[Keys.serverUrl] = serverUrl }
    }

    companion object {
        private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://")
        private val NUMERIC_HOST = Regex("[0-9.]+")
        private val IPV4 = Regex("((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)")

        /**
         * Приводит адрес к виду, который принимает Retrofit: со схемой и «/» на конце.
         * Пустая строка означает адрес по умолчанию.
         *
         * @throws InvalidServerUrl — если по такому адресу нельзя отправить запрос.
         */
        fun normalizeUrl(url: String): String {
            var u = url.trim()
            if (u.isEmpty()) return BuildConfig.API_BASE_URL
            if (u.any(Char::isWhitespace)) throw InvalidServerUrl()
            val scheme = SCHEME.find(u)?.groupValues?.get(1)
            u = when {
                scheme == null -> "http://$u"
                scheme.lowercase() == "http" || scheme.lowercase() == "https" ->
                    scheme.lowercase() + u.substring(scheme.length)
                else -> throw InvalidServerUrl()
            }
            if (!u.endsWith("/")) u += "/"

            val parsed = u.toHttpUrlOrNull() ?: throw InvalidServerUrl()
            val usable = parsed.query == null && parsed.fragment == null &&
                parsed.username.isEmpty() && parsed.password.isEmpty() &&
                // «http:/хост» и подобные опечатки разбираются как сервер с именем «http».
                parsed.host != "http" && parsed.host != "https" &&
                // Набор цифр и точек — это IP-адрес, и он должен быть полным: не «192.168.0.162.8000».
                (!NUMERIC_HOST.matches(parsed.host) || IPV4.matches(parsed.host))
            if (!usable) throw InvalidServerUrl()
            return u
        }

        fun normalizeLanguage(lang: String): String =
            lang.trim().lowercase().takeIf { it.length == 2 && it.all(Char::isLetter) } ?: "ru"
    }
}
