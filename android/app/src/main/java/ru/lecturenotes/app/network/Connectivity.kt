package ru.lecturenotes.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Есть ли сеть: чтобы показать «ждёт сети» и сразу отправить очередь, когда она вернулась. */
class Connectivity(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(manager?.activeNetwork != null)
    val online: StateFlow<Boolean> = _online.asStateFlow()

    fun watch(onAvailable: () -> Unit) {
        manager?.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _online.value = true
                    onAvailable()
                }

                override fun onLost(network: Network) {
                    _online.value = false
                }
            },
        )
    }
}
