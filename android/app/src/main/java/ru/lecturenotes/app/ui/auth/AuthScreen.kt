package ru.lecturenotes.app.ui.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.lecturenotes.app.BuildConfig
import ru.lecturenotes.app.auth.AppModeStore
import ru.lecturenotes.app.auth.AuthRepository
import ru.lecturenotes.app.data.InvalidServerUrl
import ru.lecturenotes.app.data.SettingsRepository
import ru.lecturenotes.app.network.ApiClient
import ru.lecturenotes.app.network.ServerCheck
import ru.lecturenotes.app.ui.appViewModel

/** Открытый диалог «Настройка сервера»: введённый адрес и результат проверки именно этого адреса. */
data class ServerDialogState(
    val url: String,
    val checking: Boolean = false,
    val result: ServerCheck? = null,
)

class AuthViewModel(
    private val auth: AuthRepository,
    private val mode: AppModeStore,
    private val settings: SettingsRepository,
    private val api: ApiClient,
) : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var serverDialog by mutableStateOf<ServerDialogState?>(null)
        private set
    private var serverCheck: Job? = null

    fun openServerDialog() {
        if (!BuildConfig.ALLOW_SERVER_OVERRIDE || busy) return
        viewModelScope.launch { serverDialog = ServerDialogState(settings.current().serverUrl) }
    }

    fun editServerUrl(url: String) {
        if (serverDialog == null) return
        serverCheck?.cancel()
        serverDialog = ServerDialogState(url)
    }

    fun closeServerDialog() {
        serverCheck?.cancel()
        serverDialog = null
    }

    fun checkServer() {
        val url = serverDialog?.url ?: return
        if (url.isBlank()) return rejectServerUrl(url, EMPTY_URL)
        serverCheck?.cancel()
        serverDialog = ServerDialogState(url, checking = true)
        serverCheck = viewModelScope.launch {
            val result = api.checkServer(url)
            serverDialog = ServerDialogState(url, result = result)
        }
    }

    /** Сохраняет адрес без обязательной проверки: сервер может быть ещё не запущен. */
    fun saveServerUrl() {
        val url = serverDialog?.url ?: return
        if (url.isBlank()) return rejectServerUrl(url, EMPTY_URL)
        serverCheck?.cancel()
        viewModelScope.launch {
            try {
                settings.saveServerUrl(url)
            } catch (e: InvalidServerUrl) {
                rejectServerUrl(url, ApiClient.describe(e))
                return@launch
            }
            error = null // ошибка относилась к прежнему адресу
            serverDialog = null
        }
    }

    private fun rejectServerUrl(url: String, message: String) {
        serverCheck?.cancel()
        serverDialog = ServerDialogState(url, result = ServerCheck(false, message))
    }

    fun submit(register: Boolean, email: String, password: String) {
        val e = email.trim()
        when {
            !EMAIL.matches(e) -> { error = "Введите корректный email"; return }
            password.length < MIN_PASSWORD -> { error = "Пароль — не короче $MIN_PASSWORD символов"; return }
            password.length > 128 -> { error = "Слишком длинный пароль"; return }
        }
        busy = true
        error = null
        viewModelScope.launch {
            try {
                if (register) auth.register(e, password) else auth.login(e, password)
                // Вошли в аккаунт — работаем с его конспектами; конспекты демо-режима остаются на месте.
                mode.setGuest(false)
            } catch (ex: Exception) {
                error = ApiClient.describe(ex).let {
                    if (!register && it.startsWith("Сессия")) "Неверный email или пароль" else it
                }
            } finally {
                busy = false
            }
        }
    }

    /** Демо-режим: без регистрации, сервера и интернета. */
    fun continueAsGuest() {
        if (busy) return
        viewModelScope.launch { mode.setGuest(true) }
    }

    private companion object {
        val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        const val MIN_PASSWORD = 8
        const val EMPTY_URL = "Введите адрес сервера"
    }
}

@Composable
fun AuthScreen() {
    val vm = appViewModel { AuthViewModel(it.auth, it.mode, it.settings, it.api) }
    var register by rememberSaveable { mutableStateOf(false) }
    var email by rememberSaveable { mutableStateOf("") }
    // Пароль намеренно не сохраняется в Bundle (rememberSaveable) — только в памяти.
    var password by remember { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }

    Scaffold { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Icon(Icons.Filled.MenuBook, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
            Text(if (register) "Регистрация" else "Вход", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Аккаунт нужен для распознавания речи и ИИ-коррекции. Конспекты хранятся только на телефоне.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(4.dp))
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Пароль") },
                singleLine = true,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            if (showPassword) "Скрыть пароль" else "Показать пароль",
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (!vm.busy) vm.submit(register, email, password) }),
                supportingText = { if (register) Text("Не короче 8 символов") },
                modifier = Modifier.fillMaxWidth(),
            )
            vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            Button(
                onClick = { vm.submit(register, email, password) },
                enabled = !vm.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (vm.busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(if (register) "Создать аккаунт" else "Войти")
                }
            }
            TextButton(onClick = { register = !register }) {
                Text(if (register) "Уже есть аккаунт? Войти" else "Нет аккаунта? Зарегистрироваться")
            }
            if (BuildConfig.ALLOW_SERVER_OVERRIDE) {
                TextButton(onClick = vm::openServerDialog, enabled = !vm.busy) {
                    Icon(Icons.Filled.Dns, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("Настроить сервер")
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            OutlinedButton(
                onClick = vm::continueAsGuest,
                enabled = !vm.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Продолжить без аккаунта (демо-режим)") }
            Text(
                "Без интернета и сервера: конспекты, фото и видео хранятся на телефоне, ИИ-коррекция — " +
                    "локальная имитация по правилам. Конспекты демо-режима хранятся отдельно от конспектов аккаунта.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

    vm.serverDialog?.let { state ->
        ServerDialog(
            state = state,
            onUrlChange = vm::editServerUrl,
            onCheck = vm::checkServer,
            onSave = vm::saveServerUrl,
            onDismiss = vm::closeServerDialog,
        )
    }
}

@Composable
private fun ServerDialog(
    state: ServerDialogState,
    onUrlChange: (String) -> Unit,
    onCheck: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройка сервера") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    label = { Text("Адрес сервера") },
                    supportingText = {
                        Text(
                            "Эмулятор: http://10.0.2.2:8000 · телефон: IP компьютера в той же сети Wi-Fi, " +
                                "например http://192.168.0.162:8000",
                        )
                    },
                    isError = state.result?.ok == false,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = onCheck, enabled = !state.checking, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.checking) "Проверяю…" else "Проверить соединение")
                }
                state.result?.let {
                    Text(it.message, color = if (it.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = onSave) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
