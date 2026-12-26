package ru.lecturenotes.app.network

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Ключи нейросетей можно передавать только по HTTPS. Исключение — адреса самого компьютера
 * (10.0.2.2 — это он же из эмулятора): такой трафик не выходит в сеть.
 */
object KeyTransport {
    private val LOOPBACK_HOSTS = setOf("10.0.2.2", "localhost", "127.0.0.1")

    fun isSafe(serverUrl: String): Boolean {
        val url = serverUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps || url.host in LOOPBACK_HOSTS
    }
}

/** Намеренно не IOException: это не сбой сети, повтор ничего не изменит. */
class InsecureKeyTransport : Exception(
    "Ключ не отправлен: для передачи ключей нужен HTTPS. Укажите https-адрес сервера в настройках",
)
