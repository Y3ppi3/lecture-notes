package ru.lecturenotes.app.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import ru.lecturenotes.app.auth.Session
import ru.lecturenotes.app.auth.TokenStore
import ru.lecturenotes.app.data.InvalidServerUrl
import ru.lecturenotes.app.data.SettingsRepository
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class Apis(val auth: AuthApi, val lecture: LectureApi)

/** Итог «Проверить соединение»: [message] показывается пользователю. */
data class ServerCheck(val ok: Boolean, val message: String)

/**
 * Сетевой слой. Access-токен подставляется интерсептором; при ответе 401
 * Authenticator один раз обновляет пару токенов (refresh с ротацией) и повторяет запрос.
 * Если обновить не удалось — сессия очищается, и приложение показывает экран входа.
 */
class ApiClient(private val tokens: TokenStore) {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val converter = json.asConverterFactory("application/json".toMediaType())
    private val refreshLock = Any()

    @Volatile private var cached: Pair<String, Apis>? = null

    fun get(baseUrl: String): Apis {
        cached?.let { (url, apis) -> if (url == baseUrl) return apis }
        synchronized(this) {
            cached?.let { (url, apis) -> if (url == baseUrl) return apis }
            return build(baseUrl).also { cached = baseUrl to it }
        }
    }

    /** GET /api/health по введённому (ещё не сохранённому) адресу, без токена доступа. */
    suspend fun checkServer(url: String): ServerCheck = try {
        // Общие таймауты рассчитаны на долгую обработку аудио — для проверки они слишком велики.
        val health = withTimeoutOrNull(HEALTH_TIMEOUT_MS) {
            get(SettingsRepository.normalizeUrl(url)).auth.health()
        }
        when {
            health == null -> ServerCheck(false, "Сервер не отвечает")
            health.status == "ok" -> ServerCheck(true, "Сервер доступен")
            else -> ServerCheck(false, NOT_OUR_SERVER)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ServerCheck(false, describeHealth(e))
    }

    private fun describeHealth(e: Exception): String = when {
        // TrustedHostMiddleware отвечает 400 простым текстом, если адреса нет в ALLOWED_HOSTS.
        e is HttpException && e.code() == 400 ->
            "Сервер не принимает запросы по этому адресу (400). " +
                "Добавьте IP компьютера в ALLOWED_HOSTS и перезапустите сервер."
        e is HttpException && e.code() in 300..499 -> NOT_OUR_SERVER
        e is SerializationException -> NOT_OUR_SERVER
        e is IOException -> "${describe(e)}. Проверьте адрес, Wi-Fi и что сервер запущен с --host 0.0.0.0"
        else -> describe(e)
    }

    private fun build(baseUrl: String): Apis {
        val base = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(240, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(300, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .also(NetworkDebug::install)
            .build()

        val authApi = Retrofit.Builder().baseUrl(baseUrl).client(base)
            .addConverterFactory(converter).build().create(AuthApi::class.java)

        val authed = base.newBuilder()
            .addInterceptor(AuthInterceptor())
            .authenticator(TokenAuthenticator(authApi))
            .build()
        val lectureApi = Retrofit.Builder().baseUrl(baseUrl).client(authed)
            .addConverterFactory(converter).build().create(LectureApi::class.java)
        return Apis(authApi, lectureApi)
    }

    private inner class AuthInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val token = tokens.current()?.accessToken
                ?: return chain.proceed(chain.request())
            return chain.proceed(chain.request().withBearer(token))
        }
    }

    private inner class TokenAuthenticator(private val authApi: AuthApi) : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            // Уже повторяли этот запрос — второй раз не пытаемся.
            if (response.priorResponse != null) return null
            val sentToken = response.request.header("Authorization")?.removePrefix("Bearer ")

            synchronized(refreshLock) {
                val session = tokens.current() ?: return null
                // Пока ждали блокировку, токен уже обновил другой запрос.
                if (sentToken != null && sentToken != session.accessToken) {
                    return response.request.withBearer(session.accessToken)
                }
                val refreshed = try {
                    authApi.refreshCall(RefreshRequest(session.refreshToken)).execute()
                } catch (e: IOException) {
                    return null // нет сети — сессию не трогаем, запрос завершится ошибкой
                }
                val pair = refreshed.body()
                if (!refreshed.isSuccessful || pair == null) {
                    if (refreshed.code() in 400..499) tokens.clearBlocking()
                    return null
                }
                tokens.saveBlocking(Session(pair.accessToken, pair.refreshToken, session.email))
                return response.request.withBearer(pair.accessToken)
            }
        }
    }

    companion object {
        private val TEXT = "text/plain".toMediaType()
        private const val HEALTH_TIMEOUT_MS = 15_000L
        private const val NOT_OUR_SERVER = "По этому адресу отвечает не сервер лекций"

        private fun Request.withBearer(token: String): Request =
            newBuilder().header("Authorization", "Bearer $token").build()

        fun textPart(value: String): RequestBody = value.toRequestBody(TEXT)

        fun audioPart(file: File): MultipartBody.Part =
            MultipartBody.Part.createFormData("file", "audio.m4a", file.asRequestBody("audio/mp4".toMediaType()))

        /** Понятное пользователю описание ошибки. Текст ошибки сервера уже локализован. */
        fun describe(e: Throwable): String = when (e) {
            is HttpException -> when (e.code()) {
                401 -> "Сессия истекла — войдите снова"
                else -> errorDetail(e) ?: "Ошибка сервера (${e.code()})"
            }
            is InsecureKeyTransport -> e.message.orEmpty()
            is InvalidServerUrl -> e.message.orEmpty()
            is IOException -> "Нет связи с сервером"
            else -> "Непредвиденная ошибка"
        }

        /**
         * Поле detail из ответа нашего сервера. null — ответ не от него (например, страница
         * ошибки прокси). Тело читается без «расходования»: метод можно вызывать повторно.
         */
        fun errorDetail(e: HttpException): String? = runCatching {
            val source = e.response()?.errorBody()?.source() ?: return null
            source.request(MAX_ERROR_BODY)
            val body = source.buffer.clone().readUtf8()
            Json.parseToJsonElement(body).jsonObject["detail"]?.jsonPrimitive?.content
        }.getOrNull()

        private const val MAX_ERROR_BODY = 16L * 1024
    }
}
