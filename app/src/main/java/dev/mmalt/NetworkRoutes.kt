package dev.mmalt

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.transformLatest

// Registered only for the lifetime of the foreground event collector. A VPN or
// private server may work without Android's Internet validation probe.
internal fun networkRoutes(context: Context): Flow<Long?> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val listener = object : ConnectivityManager.NetworkCallback() {
        private var active: Network? = null
        private var reported = false
        @Synchronized fun initial() {
            if (reported) return
            active = manager?.activeNetwork
            trySend(active?.networkHandle)
        }
        @Synchronized override fun onAvailable(network: Network) {
            reported = true
            active = network
            trySend(network.networkHandle)
        }
        @Synchronized override fun onLost(network: Network) {
            // A handover can report the old network's loss after the new path is active.
            if (network != active) return
            reported = true
            active = null
            trySend(null)
        }
    }
    val registered = try {
        checkNotNull(manager).registerDefaultNetworkCallback(listener)
        true
    } catch (_: RuntimeException) {
        false
    }
    if (registered) listener.initial()
    else trySend(0L) // Retain ordinary retries if the OS denies a callback.
    awaitClose {
        if (registered) runCatching { manager?.unregisterNetworkCallback(listener) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<LiveEvent>.onRoutes(routes: Flow<Long?>): Flow<LiveEvent> =
    routes.distinctUntilChanged().transformLatest { route ->
        emit(LiveEvent.Route(route != null))
        // Cancels both the old socket and any outstanding retry delay.
        if (route != null) emitAll(this@onRoutes)
    }
