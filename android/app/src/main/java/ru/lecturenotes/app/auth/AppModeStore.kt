package ru.lecturenotes.app.auth

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import ru.lecturenotes.app.data.Workspace

private val Context.modeStore by preferencesDataStore(name = "app_mode")

/**
 * Режим работы приложения.
 *
 *  - **Аккаунт** — вход на сервер: распознавание речи и ИИ-коррекция выполняются сервером.
 *  - **Демо-режим (гость)** — без регистрации, сервера и интернета: всё хранится на телефоне,
 *    ИИ-коррекция — локальная имитация по правилам, расшифровка аудио — демонстрационная.
 *
 * Флаг гостя хранится отдельно от сессии: вход в аккаунт и выход из него не трогают
 * конспекты демо-режима, и наоборот (см. [Workspace]).
 */
class AppModeStore(private val context: Context, tokens: TokenStore, scope: CoroutineScope) {

    private val key = booleanPreferencesKey("guest")

    private val _guest = MutableStateFlow(false)
    val guest: StateFlow<Boolean> = _guest.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Текущее пространство конспектов; null — никто не вошёл (показывается экран входа). */
    val workspace: StateFlow<String?> = combine(tokens.session, _guest) { session, guest ->
        resolve(hasSession = session != null, guest = guest)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun load() {
        if (_loaded.value) return
        _guest.value = runCatching { context.modeStore.data.first()[key] ?: false }.getOrDefault(false)
        _loaded.value = true
    }

    suspend fun setGuest(enabled: Boolean) {
        context.modeStore.edit { it[key] = enabled }
        _guest.value = enabled
    }

    companion object {
        /** Сессия аккаунта важнее флага гостя: войдя, человек работает со своими конспектами. */
        fun resolve(hasSession: Boolean, guest: Boolean): String? = when {
            hasSession -> Workspace.ACCOUNT
            guest -> Workspace.GUEST
            else -> null
        }
    }
}
