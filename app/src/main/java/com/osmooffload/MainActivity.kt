package com.osmooffload

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val vm: OffloadViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { App(vm) }
            }
        }
    }
}

private fun requiredPermissions(): Array<String> {
    val p = ArrayList<String>()
    if (Build.VERSION.SDK_INT >= 31) {
        p.add(Manifest.permission.BLUETOOTH_SCAN)
        p.add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.NEARBY_WIFI_DEVICES)
    else p.add(Manifest.permission.ACCESS_FINE_LOCATION)
    return p.toTypedArray()
}

@Composable
private fun Menu(label: String, entries: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text(label, fontSize = 13.sp) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            entries.forEach { (text, action) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; action() })
            }
        }
    }
}

private fun fmtTime(sec: Float): String {
    val t = (sec * 10).toInt()
    return "%d:%02d.%d".format(t / 600, (t / 10) % 60, t % 10)
}

/**
 * Player tuned for the camera's hotspot: larger buffer before (re)starting, generous HTTP retries
 * (the camera's server sends transient 404/500s), and automatic re-prepare at the same position
 * after a playback error, so a stall recovers without pause/play.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private fun buildCameraPlayer(ctx: android.content.Context, url: String): ExoPlayer {
    val http = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(8_000)
        .setReadTimeoutMs(8_000)
        .setAllowCrossProtocolRedirects(false)
    val source = DefaultMediaSourceFactory(ctx)
        .setDataSourceFactory(http)
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(12))
    val load = DefaultLoadControl.Builder()
        .setBufferDurationsMs(20_000, 60_000, 2_500, 5_000)
        .build()
    val player = ExoPlayer.Builder(ctx).setMediaSourceFactory(source).setLoadControl(load).build()
    var lastState = -1
    var recoveries = 0
    player.addListener(object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING && lastState == Player.STATE_READY) AppLog.i("play", "buffering at ${player.currentPosition} ms")
            if (state == Player.STATE_READY) recoveries = 0
            lastState = state
        }

        override fun onPlayerError(error: PlaybackException) {
            AppLog.e("play", "playback error: ${error.errorCodeName}", error)
            if (recoveries++ < 5) {
                val pos = player.currentPosition
                val resume = player.playWhenReady
                player.seekTo(pos)
                player.prepare()
                player.playWhenReady = resume
                AppLog.i("play", "recovering at $pos ms (attempt $recoveries)")
            }
        }
    })
    player.setMediaItem(MediaItem.fromUri(url))
    player.playWhenReady = false
    player.prepare()
    return player
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrimScreen(t: TrimUi, vm: OffloadViewModel) {
    val ctx = LocalContext.current
    val player = remember(t.playUrl) {
        t.playUrl?.let { url ->
            buildCameraPlayer(ctx, url)
        }
    }
    DisposableEffect(player) { onDispose { player?.release() } }

    var posMs by remember { mutableLongStateOf(0L) }
    var stopAtMs by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        while (true) {
            posMs = p.currentPosition
            if (stopAtMs >= 0 && posMs >= stopAtMs) { p.pause(); stopAtMs = -1 }
            delay(100)
        }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().padding(12.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Trim before download", style = MaterialTheme.typography.titleLarge)
        Text(t.rec.name + if (t.proxy) "  (preview: low-res LRF)" else "  (preview: streams the original)", fontSize = 13.sp)

        if (player != null) {
            AndroidView(
                factory = { PlayerView(it).apply { this.player = player; useController = true; keepScreenOn = true } },
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            )
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.surfaceVariant))
        }

        if (t.loading) {
            Text("Reading the video index...")
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        t.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (!t.loading && t.durationUs > 0) {
            val durS = t.durationUs / 1_000_000f
            var range by remember(t.rec.mediaPath) { mutableStateOf(0f..durS) }
            var movedStart by remember { mutableStateOf(true) }
            fun apply(r: ClosedFloatingPointRange<Float>) { range = r; vm.setRange(r.start, r.endInclusive) }
            val posS = posMs / 1000f

            Text("Now ${fmtTime(posS)}   |   Start ${fmtTime(range.start)}   End ${fmtTime(range.endInclusive)}")
            RangeSlider(
                value = range,
                onValueChange = {
                    movedStart = it.start != range.start
                    apply(it)
                },
                valueRange = 0f..durS,
                onValueChangeFinished = {
                    player?.pause()
                    stopAtMs = -1
                    player?.seekTo(((if (movedStart) range.start else range.endInclusive) * 1000).toLong())
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { if (posS < range.endInclusive) apply(posS..range.endInclusive) }) { Text("Start here") }
                OutlinedButton(onClick = { if (posS > range.start) apply(range.start..posS) }) { Text("End here") }
                Button(onClick = {
                    player?.let { p ->
                        p.seekTo((range.start * 1000).toLong())
                        stopAtMs = (range.endInclusive * 1000).toLong()
                        p.play()
                    }
                }, enabled = player != null) { Text("Play cut") }
            }
            val len = range.endInclusive - range.start
            Text("Length ${fmtTime(len)}, about ${fmtBytes(t.estimateBytes)} to download")
            Text(
                "The cut is lossless, so the clip may start a moment earlier (at the previous keyframe).",
                fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { player?.pause(); vm.downloadTrim() }, enabled = len >= 0.5f) { Text("Download trimmed") }
                OutlinedButton(onClick = { player?.pause(); vm.downloadFull() }) { Text("Download full") }
            }
        }
        OutlinedButton(onClick = vm::closeTrim) { Text("Back") }
    }
}

@Composable
private fun App(vm: OffloadViewModel) {
    val s by vm.ui.collectAsStateWithLifecycle()
    val log by AppLog.lines.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var showLog by remember { mutableStateOf(true) }

    LocalView.current.keepScreenOn = s.busy

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) vm.scan() else AppLog.e("perm", "permissions denied: $res")
    }
    fun scanWithPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) vm.scan() else launcher.launch(missing.toTypedArray())
    }

    BackHandler(enabled = s.trim != null) { vm.closeTrim() }
    val trim = s.trim
    if (trim != null) {
        TrimScreen(trim, vm)
        return
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("OsmoOffload " + remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "" }, style = MaterialTheme.typography.titleLarge)
        Text(s.phase, style = MaterialTheme.typography.bodyLarge)
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = ::scanWithPermissions, enabled = !s.busy) { Text("Scan") }
            if (s.connected || s.busy) OutlinedButton(onClick = vm::disconnect) { Text("Disconnect") }
        }

        if (s.currentName.isNotEmpty()) {
            Text("${s.currentName}  ${fmtBytes(s.currentDone)} / ${fmtBytes(s.currentTotal)}  (${s.doneFiles}/${s.totalFiles})")
            LinearProgressIndicator(
                progress = { if (s.currentTotal > 0) s.currentDone.toFloat() / s.currentTotal else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(onClick = vm::cancelTransfer) { Text("Cancel transfer") }
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!s.connected) {
                itemsIndexed(s.cameras) { _, cam ->
                    Column(
                        Modifier.fillMaxWidth().clickable(enabled = !s.busy) { vm.connect(cam) }.padding(vertical = 8.dp),
                    ) {
                        Text("${cam.name.ifEmpty { "(no name)" }}  -  ${cam.modelName}", style = MaterialTheme.typography.titleMedium)
                        Text("${cam.address}  rssi ${cam.rssi}", fontSize = 12.sp)
                    }
                    HorizontalDivider()
                }
            } else {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Menu("Sort: ${s.sort.label}", SortMode.entries.map { it.label to { vm.setSort(it) } })
                        Menu("Show: ${s.filter.label}", FilterMode.entries.map { it.label to { vm.setFilter(it) } })
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Menu("Type: ${s.kind.label}", KindMode.entries.map { it.label to { vm.setKind(it) } })
                        Menu(
                            "Day: ${s.day ?: "All"}",
                            listOf<Pair<String, () -> Unit>>("All" to { vm.setDay(null) }) + s.days.map { d -> d to { vm.setDay(d) } },
                        )
                    }
                }
                item {
                    val selected = s.files.filter { it.selected }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = vm::selectNew, enabled = !s.busy) { Text("Select new") }
                        OutlinedButton(onClick = vm::selectNone, enabled = !s.busy) { Text("None") }
                        Button(onClick = vm::downloadSelected, enabled = !s.busy && selected.isNotEmpty()) {
                            Text("Download")
                        }
                    }
                    Text(
                        "${s.visible.size} of ${s.files.size} shown" +
                            if (selected.isNotEmpty()) ", ${selected.size} selected (${fmtBytes(selected.sumOf { it.rec.size })})" else "",
                        fontSize = 12.sp,
                    )
                }
                items(s.visible, key = { it.rec.mediaPath }) { row ->
                    val path = row.rec.mediaPath
                    Row(Modifier.fillMaxWidth().clickable(enabled = !s.busy) { vm.toggle(path) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = row.selected, onCheckedChange = { vm.toggle(path) }, enabled = !s.busy)
                        Box(Modifier.size(width = 72.dp, height = 44.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
                            s.thumbs[row.rec.mediaPath]?.let {
                                Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            }
                        }
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(row.rec.name, fontSize = 13.sp)
                            Text(
                                fmtBytes(row.rec.size) + if (row.onPhone) "  -  already on phone" else "",
                                fontSize = 12.sp,
                            )
                        }
                        if (row.rec.isVideo) TextButton(onClick = { vm.openTrim(row.rec) }, enabled = !s.busy) { Text("Trim") }
                        else Text("Photo", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp))
                    }
                }
                item {
                    if (s.canLoadOlder) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                            OutlinedButton(onClick = vm::loadOlder, enabled = !s.busy) { Text("Load older") }
                            OutlinedButton(onClick = vm::loadAll, enabled = !s.busy) { Text("Load all") }
                        }
                    } else {
                        Text("All files on the camera are loaded.", fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide log" else "Show log") }
            OutlinedButton(onClick = { clipboard.setText(AnnotatedString(log.joinToString("\n"))) }) { Text("Copy log") }
        }
        if (showLog) {
            LazyColumn(Modifier.fillMaxWidth().weight(0.8f), reverseLayout = true) {
                items(log.asReversed()) { line ->
                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
            }
        }
    }
}
