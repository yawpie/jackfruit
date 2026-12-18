package app.jackfruit.remote

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.net.ssl.SSLException

class Jackfruit : Application() {
    internal val remote by lazy { RemoteStore(this) }
}

internal data class UiState(
    val address: String? = null,
    val connection: Int = R.string.unpaired,
    val busy: Boolean = false,
    val playback: Playback = Playback(),
    val audioAvailable: Boolean = false,
    val streaming: Boolean = false,
    val seekCount: Long = 0,
) {
    val ready get() = !busy && connection == R.string.connected
}

// Compose and the optional playback service share one command queue and poll loop.
internal class RemoteStore(context: Context) {
    private val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = Mutex()
    private val notices = Channel<Int>(Channel.BUFFERED)
    val messages = notices.receiveAsFlow()
    var client = SonoraClient.restore(prefs)
        private set
    private val ui = MutableStateFlow(client?.let { UiState(it.address, R.string.connecting) } ?: UiState())
    val state = ui.asStateFlow()

    init {
        scope.launch {
            ui.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { active ->
                while (active && isActive) {
                    val target = client
                    if (target != null && !ui.value.busy) {
                        requests.withLock { refresh(target) }
                    }
                    delay(1000)
                }
            }
        }
    }

    fun pair(qr: String) {
        if (client != null || ui.value.busy) return
        ui.value = UiState(connection = R.string.pairing, busy = true)
        scope.launch {
            try {
                val paired = withContext(Dispatchers.IO) { SonoraClient.pair(qr) }
                paired.save(prefs)
                client = paired
                ui.value = UiState(paired.address, R.string.connecting)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ui.value = UiState(connection = if (e is IllegalArgumentException) R.string.invalid_qr else R.string.pair_failed)
            }
        }
    }

    fun forget(message: Int = R.string.unpaired) {
        client = null
        prefs.edit().clear().apply()
        ui.value = UiState(connection = message)
    }

    private fun failed(error: Exception) {
        val status = (error as? SonoraClient.HttpError)?.status
        if (status == 401) return forget(R.string.pair_again)
        val message = when {
            status == 503 -> R.string.desktop_closed
            error is SSLException -> R.string.identity_changed
            else -> R.string.connection_lost
        }
        ui.value = ui.value.copy(connection = message, busy = false, streaming = false)
    }

    private suspend fun refresh(target: SonoraClient, command: String? = null) {
        try {
            val (playback, audio) = withContext(Dispatchers.IO) {
                val json = target.state()
                json.playback() to json.optBoolean("audio")
            }
            val old = ui.value
            if (client !== target || old.busy && command == null) return
            ui.value = old.copy(connection = R.string.connected, busy = false,
                playback = playback, audioAvailable = audio,
                seekCount = if (command == "seek") old.seekCount + 1 else old.seekCount)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (client === target && (!ui.value.busy || command != null)) failed(e)
        }
    }

    fun send(name: String, arguments: Map<String, Any> = emptyMap()) {
        val target = client ?: return
        if (!ui.value.ready) return
        ui.value = ui.value.copy(busy = true)
        scope.launch {
            requests.withLock {
                try {
                    withContext(Dispatchers.IO) { target.command(name, arguments) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    val status = (e as? SonoraClient.HttpError)?.status
                    notices.trySend(if (status == 422 && name in listOf("add", "play-next"))
                        R.string.queue_failed else R.string.command_failed)
                    if (status != 422) {
                        failed(e)
                        return@withLock
                    }
                }
                refresh(target, name)
            }
        }
    }

    fun seek(uid: String, seconds: Int) {
        ui.value.playback.seek(uid, seconds)?.let { send("seek", it) }
    }

    fun stream(enabled: Boolean, error: Boolean = false) {
        ui.value = ui.value.copy(streaming = enabled)
        if (error) notices.trySend(R.string.audio_failed)
    }
}
