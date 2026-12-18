@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.jackfruit.remote

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import kotlinx.coroutines.*
import java.io.IOException
import java.io.InputStream
import javax.net.ssl.HttpsURLConnection

// Only the pinned connection may see the bearer token. This is a live feed, never a byte range.
private class LiveAudio(private val client: SonoraClient) : BaseDataSource(true) {
    private var connection: HttpsURLConnection? = null
    private var input: InputStream? = null

    override fun getUri(): Uri = Uri.parse("jackfruit:///audio.wav")

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        if (dataSpec.position != 0L) throw IOException("Live audio cannot resume by offset")
        val stream = client.audio()
        connection = stream
        if (stream.responseCode != 200) throw SonoraClient.HttpError(stream.responseCode)
        input = stream.inputStream
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = checkNotNull(input).read(buffer, offset, length)
        if (count > 0) bytesTransferred(count)
        return count
    }

    override fun close() {
        try {
            input?.close()
        } finally {
            connection?.disconnect()
            connection = null
            if (input != null) transferEnded()
            input = null
        }
    }
}

class PlaybackService : MediaSessionService() {
    private val remote get() = (application as Jackfruit).remote
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var audio: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var controls: SonoraPlayer
    private var retry: Job? = null
    private var retries = 0

    override fun onCreate() {
        super.onCreate()
        controls = SonoraPlayer(remote)
        val open = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, controls).setSessionActivity(open).build()
        addSession(session)
        audio = ExoPlayer.Builder(this)
            .setLoadControl(DefaultLoadControl.Builder()
                .setBufferDurationsMs(500, 1500, 200, 400).build())
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        audio.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = reconnect()
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) reconnect()
                if (state == Player.STATE_READY) retries = 0
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)) {
                    remote.stream(false)
                }
            }
        })
        scope.launch {
            var last: UiState? = null
            remote.state.collect { state ->
                if (!state.streaming) {
                    audio.stop()
                    controls.update(Playback())
                    stopSelf()
                    return@collect
                }
                val old = last
                last = state
                controls.update(state.playback)
                val current = state.playback
                if (!current.playing || !state.audioAvailable) {
                    retry?.cancel()
                    if (audio.playbackState != Player.STATE_IDLE) audio.stop()
                } else if (old == null || !old.playback.playing || !old.audioAvailable ||
                    current.song != old.playback.song || state.seekCount != old.seekCount ||
                    current.position < old.playback.position || current.position > old.playback.position + 3) {
                    retry?.cancel()
                    retries = 0
                    listen()
                }
            }
        }
    }

    private fun listen() {
        val client = remote.client ?: return
        val source = ProgressiveMediaSource.Factory { LiveAudio(client) }
            .createMediaSource(MediaItem.fromUri("jackfruit:///audio.wav"))
        audio.setMediaSource(source)
        audio.prepare()
        audio.play()
    }

    private fun reconnect() {
        if (retry?.isActive == true) return
        retry = scope.launch {
            delay(500)
            val state = remote.state.value
            if (!state.streaming || !state.playback.playing || !state.audioAvailable) return@launch
            if (++retries <= 3) listen() else remote.stream(false, error = true)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        scope.cancel()
        session.release()
        controls.release()
        audio.release()
        remote.stream(false)
        super.onDestroy()
    }
}

// The session timeline belongs to Sonora. Seeking in the live WAV itself would target stale bytes.
private class SonoraPlayer(private val remote: RemoteStore) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var playback = Playback()

    fun update(value: Playback) {
        playback = value
        invalidateState()
    }

    override fun getState(): State {
        val p = playback
        val commands = Player.Commands.Builder().addAll(
            COMMAND_GET_CURRENT_MEDIA_ITEM, COMMAND_GET_METADATA, COMMAND_GET_TIMELINE,
            COMMAND_GET_AUDIO_ATTRIBUTES, COMMAND_RELEASE, COMMAND_STOP,
        )
        if (p.canPlay) commands.add(COMMAND_PLAY_PAUSE)
        if (p.previous.isNotEmpty()) commands.add(COMMAND_SEEK_TO_PREVIOUS)
        if (p.upcoming.isNotEmpty()) commands.add(COMMAND_SEEK_TO_NEXT)
        if (p.seekUid != null) commands.add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        val state = State.Builder().setAvailableCommands(commands.build())
        val song = p.song ?: return state.build()
        val queue = listOfNotNull(p.previous.lastOrNull(), song, p.upcoming.firstOrNull())
        val index = if (p.previous.isEmpty()) 0 else 1
        val items = queue.mapIndexed { i, track ->
            val id = track.uid ?: "row-$i"
            val metadata = MediaMetadata.Builder().setTitle(track.title).setArtist(track.artists).build()
            val item = MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata).build()
            val data = MediaItemData.Builder(id).setMediaItem(item).setIsSeekable(i == index && p.seekUid != null)
            if (i == index && p.duration > 0) data.setDurationUs(p.duration * 1_000_000L)
            data.build()
        }
        return state.setPlaylist(items).setCurrentMediaItemIndex(index)
            .setContentPositionMs(p.position * 1000L)
            .setPlaybackState(if (p.loading) STATE_BUFFERING else STATE_READY)
            .setPlayWhenReady(p.playing, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = Futures.immediateVoidFuture().also {
        remote.send(if (playWhenReady) "play" else "pause")
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) =
        Futures.immediateVoidFuture().also {
            when (seekCommand) {
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> remote.send("next")
                COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> remote.send("previous")
                COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> playback.seekUid?.let { remote.seek(it, (positionMs / 1000).toInt()) }
            }
        }

    override fun handleStop() = Futures.immediateVoidFuture().also { remote.stream(false) }

    override fun handleRelease() = Futures.immediateVoidFuture()
}
