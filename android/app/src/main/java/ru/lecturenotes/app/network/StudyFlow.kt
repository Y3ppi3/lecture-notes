package ru.lecturenotes.app.network

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import ru.lecturenotes.app.BuildConfig
import ru.lecturenotes.app.data.InvalidServerUrl
import ru.lecturenotes.app.data.LectureEntity
import ru.lecturenotes.app.data.LectureLink
import ru.lecturenotes.app.data.SettingsRepository
import java.io.IOException
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit

@Serializable
data class LectureImportRequest(
    val fragment: String,
    @SerialName("lecture_title") val lectureTitle: String,
    @SerialName("lecture_url") val lectureUrl: String,
)

/** [path] — страница черновика на том же адресе StudyFlow. */
@Serializable
data class LectureImportResponse(val id: String, val path: String, val saved: Boolean)

interface StudyFlowApi {
    @POST("api/lecture-imports")
    suspend fun importLecture(@Body body: LectureImportRequest): LectureImportResponse
}

private val Context.studyFlowStore by preferencesDataStore(name = "studyflow")

/**
 * Передача фрагмента лекции в StudyFlow — отдельный дневник заданий со своим сервером и аккаунтом.
 * Создаётся только черновик: предмет и сохранение студент подтверждает в самом StudyFlow.
 *
 * HTTP-клиент свой, а не из [ApiClient]: токен LectureNotes не должен попасть на чужой сервер.
 */
class StudyFlow(private val context: Context) {

    private val addressKey = stringPreferencesKey("address")
    private val converter = Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType())
    private val http by lazy {
        OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
    }

    suspend fun address(): String = context.studyFlowStore.data.first()[addressKey] ?: DEFAULT_ADDRESS

    /** Отправляет фрагмент и возвращает адрес черновика. Рабочий адрес StudyFlow запоминается. */
    suspend fun send(address: String, lecture: LectureEntity, fragment: String): String {
        if (address.isBlank()) throw InvalidServerUrl()
        val baseUrl = SettingsRepository.normalizeUrl(address)
        val api = Retrofit.Builder().baseUrl(baseUrl).client(http).addConverterFactory(converter).build()
            .create(StudyFlowApi::class.java)
        val title = lecture.title.ifBlank { "Без названия" }
        val draft = api.importLecture(LectureImportRequest(fragment, title, LectureLink.of(lecture).toString()))
        // Адрес склеивается строкой: без «/» в начале ответ вида «@чужой.сайт» сменил бы сервер.
        if (!draft.path.startsWith("/")) throw SerializationException("path не начинается с «/»")
        context.studyFlowStore.edit { it[addressKey] = baseUrl }
        return baseUrl.trimEnd('/') + draft.path
    }

    companion object {
        /** Ограничение StudyFlow на длину задания. */
        const val MAX_FRAGMENT = 4_000

        /** Адрес сайта StudyFlow из эмулятора; в release-сборке его вводит пользователь. */
        val DEFAULT_ADDRESS = if (BuildConfig.DEBUG) "http://10.0.2.2:5173/" else ""

        fun describe(e: Exception): String = when (e) {
            is InvalidServerUrl -> "Неверный адрес StudyFlow. Нужен вид https://домен или http://10.0.2.2:5173"
            is HttpException -> ApiClient.errorDetail(e)?.takeIf { e.code() == 429 } ?: when (e.code()) {
                in 500..599 -> "Сервер StudyFlow не отвечает (${e.code()}). Проверьте, что он запущен"
                422 -> "StudyFlow не принял фрагмент (422)"
                else -> NOT_STUDYFLOW
            }
            is SerializationException -> NOT_STUDYFLOW
            is UnknownServiceException -> "Нужен https-адрес StudyFlow: эта сборка не отправляет данные по HTTP"
            is IOException -> "Нет связи с StudyFlow. Проверьте адрес и что StudyFlow запущен"
            else -> "Не удалось отправить фрагмент"
        }

        private const val NOT_STUDYFLOW = "По этому адресу отвечает не StudyFlow"
    }
}
