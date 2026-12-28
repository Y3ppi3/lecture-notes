package ru.lecturenotes.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import ru.lecturenotes.app.auth.AppModeStore
import ru.lecturenotes.app.data.LectureLink
import ru.lecturenotes.app.ui.ai.AiKeysScreen
import ru.lecturenotes.app.ui.auth.AuthScreen
import ru.lecturenotes.app.ui.lecture.LectureScreen
import ru.lecturenotes.app.ui.list.LecturesScreen
import ru.lecturenotes.app.ui.settings.SettingsScreen
import ru.lecturenotes.app.ui.theme.LectureNotesTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_LECTURE_ID = "open_lecture_id"
    }

    /** Лекция, которую нужно открыть (из уведомления о записи). */
    private val pendingLectureId = mutableLongStateOf(-1L)

    /** Лекция, на которую ведёт ссылка из другого приложения (StudyFlow). */
    private val pendingLink = mutableStateOf<LectureLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) readIntent(intent)
        val container = (application as LectureNotesApp).container
        val tokens = container.tokens
        val mode = container.mode

        setContent {
            LectureNotesTheme {
                val tokensLoaded by tokens.loaded.collectAsState()
                val modeLoaded by mode.loaded.collectAsState()
                val session by tokens.session.collectAsState()
                val guest by mode.guest.collectAsState()
                // Пространство конспектов: аккаунт (есть сессия) или демо-режим без входа.
                // Считается здесь же, чтобы при запуске не мелькал экран входа.
                val workspace = AppModeStore.resolve(hasSession = session != null, guest = guest)
                when {
                    !tokensLoaded || !modeLoaded -> Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {}
                    workspace == null -> AuthScreen()
                    // Смена режима начинает навигацию заново: экраны другого режима не остаются в стеке.
                    else -> key(workspace) { AppNavigation(workspace) }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun AppNavigation(workspace: String) {
        val nav = rememberNavController()
        val openId = pendingLectureId.longValue
        LaunchedEffect(openId) {
            if (openId > 0) {
                nav.navigate("lecture/$openId") { launchSingleTop = true }
                pendingLectureId.longValue = -1L
            }
        }
        val link = pendingLink.value
        LaunchedEffect(link) {
            if (link == null) return@LaunchedEffect
            val lecture = (application as LectureNotesApp).container.repo.getLecture(link.id)
            withContext(Dispatchers.Main.immediate) {
                if (link.matches(lecture, workspace)) {
                    nav.navigate("lecture/${link.id}") { launchSingleTop = true }
                } else {
                    Toast.makeText(this@MainActivity, R.string.link_not_found, Toast.LENGTH_LONG).show()
                }
            }
            pendingLink.value = null
        }

        NavHost(navController = nav, startDestination = "lectures") {
            composable("lectures") {
                LecturesScreen(
                    onOpen = { id -> nav.navigate("lecture/$id") },
                    onSettings = { nav.navigate("settings") },
                )
            }
            composable(
                "lecture/{id}",
                arguments = listOf(navArgument("id") { type = NavType.LongType }),
            ) { entry ->
                LectureScreen(
                    lectureId = entry.arguments?.getLong("id") ?: -1L,
                    onBack = { nav.popBackStack() },
                    onSettings = { nav.navigate("settings") },
                )
            }
            composable("settings") {
                SettingsScreen(onBack = { nav.popBackStack() }, onAiKeys = { nav.navigate("ai") })
            }
            composable("ai") {
                AiKeysScreen(onBack = { nav.popBackStack() })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val container = (application as LectureNotesApp).container
        container.appScope.launch { container.processor.kickQueue() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readIntent(intent)
    }

    private fun readIntent(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_LECTURE_ID, -1L) ?: -1L
        if (id > 0) pendingLectureId.longValue = id
        LectureLink.parse(intent?.data)?.let { pendingLink.value = it }
    }
}
