package app.jackfruit.remote

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight.Companion.Bold
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val colors = darkColorScheme(
    primary = Color(0xFFFFA48B), onPrimary = Color(0xFF151413),
    background = Color(0xFF151413), surface = Color(0xFF272321),
    onBackground = Color(0xFFFBF2EC), onSurface = Color(0xFFFBF2EC),
    onSurfaceVariant = Color(0xFFCABDB7),
)

class PlayerActivity : ComponentActivity() {
    private val remote get() = (application as Jackfruit).remote
    private val scan = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let(remote::pair)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                remote.messages.collect { Toast.makeText(this@PlayerActivity, it, Toast.LENGTH_LONG).show() }
            }
        }
        setContent {
            MaterialTheme(colorScheme = colors) {
                val state by remote.state.collectAsStateWithLifecycle()
                Surface(color = colors.background, contentColor = colors.onBackground) {
                    Screen(state, remote) {
                        scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt(getString(R.string.scan_prompt)).setBeepEnabled(false)
                            .setOrientationLocked(false))
                    }
                }
            }
        }
    }
}

@Composable
private fun Screen(state: UiState, remote: RemoteStore, scan: () -> Unit) {
    val playback = state.playback
    val paired = state.address != null
    var adding by rememberSaveable(paired) { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding(), contentPadding = PaddingValues(20.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.mipmap.ic_launcher_round), null, Modifier.size(40.dp))
                Text(stringResource(R.string.app_name), Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
                    fontSize = 25.sp, fontWeight = Bold)
                Button(onClick = { if (paired) remote.forget() else scan() }, enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.onSurface)) {
                    val label = stringResource(if (paired) R.string.disconnect else R.string.pair)
                    Text(stringResource(if (paired) R.string.forget else R.string.pair),
                        Modifier.clearAndSetSemantics { contentDescription = label })
                }
            }
            Text(stringResource(state.connection, state.address.orEmpty()), color = colors.onSurfaceVariant, fontSize = 14.sp)
            Spacer(Modifier.height(16.dp))
        }
        if (!paired) {
            item { Text(stringResource(R.string.pair_help)) }
            return@LazyColumn
        }
        item { PlayerCard(state, remote) }
        if (state.audioAvailable || state.streaming) item {
            val context = LocalContext.current
            val enabled = state.streaming || state.ready && playback.playing
            Row(Modifier.fillMaxWidth().toggleable(state.streaming, enabled = enabled) { listen ->
                remote.stream(listen)
                if (listen) context.startService(Intent(context, PlaybackService::class.java))
            }, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.audio_phone), Modifier.weight(1f))
                Switch(checked = state.streaming, onCheckedChange = null, enabled = enabled)
            }
        }
        item {
            Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.queue), Modifier.weight(1f).semantics { heading() },
                    fontSize = 22.sp, fontWeight = Bold)
                Button(onClick = { adding = true }, enabled = state.ready) { Text(stringResource(R.string.add)) }
            }
        }
        for ((label, songs) in listOf(R.string.upcoming to playback.upcoming, R.string.previous to playback.previous)) {
            if (songs.isEmpty()) continue
            item { Text(stringResource(label), Modifier.padding(vertical = 10.dp).semantics { heading() },
                color = colors.primary, fontWeight = Bold, fontSize = 14.sp) }
            items(songs) { song ->
                val uid = song.uid
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = state.ready && uid != null) {
                        if (uid != null) remote.send("select", mapOf("uid" to uid))
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(song.title, fontWeight = Bold)
                        if (song.artists.isNotEmpty()) Text(song.artists, fontSize = 14.sp, color = colors.onSurfaceVariant)
                    }
                    if (uid != null) Icon(painterResource(R.drawable.ic_play), null, tint = colors.primary)
                }
            }
        }
        if (playback.upcoming.isEmpty() && playback.previous.isEmpty()) {
            item { Text(stringResource(R.string.queue_empty), color = colors.onSurfaceVariant) }
        }
        if (playback.truncated) item { Text(stringResource(R.string.queue_truncated), color = colors.onSurfaceVariant) }
    }
    if (paired && adding) AddDialog(state.ready, remote) { adding = false }
}

@Composable
private fun PlayerCard(state: UiState, remote: RemoteStore) {
    val p = state.playback
    val label = when (p.status) {
        "playing" -> R.string.playing
        "paused" -> R.string.paused
        "loading" -> R.string.loading
        else -> R.string.idle
    }
    Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(Color(0xFF4D342D), colors.surface)),
        RoundedCornerShape(20.dp)).padding(16.dp)) {
        Text(stringResource(label), color = colors.primary, fontSize = 14.sp, fontWeight = Bold)
        Text(p.song?.title ?: stringResource(R.string.no_track), Modifier.padding(top = 12.dp),
            fontWeight = Bold, fontSize = 28.sp, lineHeight = 34.sp)
        Text(p.song?.artists.orEmpty(), color = colors.onSurfaceVariant)
        key(p.seekUid, p.duration, state.ready) {
            var drag by remember { mutableStateOf<Float?>(null) }
            val seconds = drag?.roundToInt() ?: p.position
            val seekLabel = stringResource(R.string.seek)
            Slider(value = drag ?: p.position.coerceAtMost(p.duration).toFloat(),
                colors = SliderDefaults.colors(inactiveTrackColor = colors.onSurfaceVariant.copy(alpha = 0.3f)),
                onValueChange = { drag = it }, valueRange = 0f..p.duration.coerceAtLeast(1).toFloat(),
                enabled = state.ready && p.seekUid != null,
                modifier = Modifier.semantics { contentDescription = seekLabel },
                onValueChangeFinished = {
                    val uid = p.seekUid
                    if (uid != null && drag != null) remote.seek(uid, drag!!.roundToInt())
                    drag = null
                })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(DateUtils.formatElapsedTime(seconds.toLong()), color = colors.onSurfaceVariant, fontSize = 13.sp)
                Text(if (p.duration > 0) DateUtils.formatElapsedTime(p.duration.toLong()) else "–:––",
                    color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton({ remote.send("previous") }, enabled = state.ready && p.previous.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_skip), stringResource(R.string.prev),
                    Modifier.size(34.dp).graphicsLayer { scaleX = -1f })
            }
            FilledIconButton({ remote.send(if (p.playing) "pause" else "play") },
                Modifier.size(66.dp), enabled = state.ready && p.canPlay, shape = CircleShape) {
                Icon(painterResource(if (p.playing) R.drawable.ic_pause else R.drawable.ic_play),
                    stringResource(if (p.playing) R.string.pause else R.string.play), Modifier.size(38.dp))
            }
            IconButton({ remote.send("next") }, enabled = state.ready && p.upcoming.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_skip), stringResource(R.string.next), Modifier.size(34.dp))
            }
        }
    }
}

@Composable
private fun AddDialog(ready: Boolean, remote: RemoteStore, dismiss: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var local by rememberSaveable { mutableStateOf(false) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    fun submit(command: String) {
        invalid = query.isBlank()
        if (!invalid && ready) {
            remote.send(command, mapOf("query" to query.trim(), "local" to local))
            dismiss()
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.add)) }, text = {
        Column {
            OutlinedTextField(query, { query = it.take(160); invalid = false }, singleLine = true,
                label = { Text(stringResource(R.string.query)) }, isError = invalid)
            if (invalid) Text(stringResource(R.string.query_required), color = colors.error)
            Row(Modifier.toggleable(local) { local = it }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(local, null, Modifier.padding(12.dp))
                Text(stringResource(R.string.local_library))
            }
        }
    }, confirmButton = {
        Column(horizontalAlignment = Alignment.End) {
            TextButton({ submit("play-next") }, enabled = ready) { Text(stringResource(R.string.add_next)) }
            Button({ submit("add") }, enabled = ready) { Text(stringResource(R.string.add_last)) }
            TextButton(dismiss) { Text(stringResource(R.string.dismiss)) }
        }
    })
}
