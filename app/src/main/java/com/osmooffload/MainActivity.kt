package com.osmooffload

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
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

private fun fmtTime(sec: Float): String {
    val t = (sec * 10).toInt()
    return "%d:%02d.%d".format(t / 600, (t / 10) % 60, t % 10)
}

@Composable
private fun FrameBox(bmp: Bitmap?) {
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrimScreen(t: TrimUi, vm: OffloadViewModel) {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Trim before download", style = MaterialTheme.typography.titleLarge)
        Text(t.rec.name)
        if (t.loading) {
            Text("Loading preview. Only the file index and a few keyframes are read, not the whole video.")
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        t.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!t.loading && t.durationUs > 0) {
            val durS = t.durationUs / 1_000_000f
            var range by remember(t.rec.mediaPath) { mutableStateOf(0f..durS) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { Text("Start ${fmtTime(range.start)}"); FrameBox(t.startBmp) }
                Column(Modifier.weight(1f)) { Text("End ${fmtTime(range.endInclusive)}"); FrameBox(t.endBmp) }
            }
            RangeSlider(
                value = range,
                onValueChange = { range = it; vm.setRange(it.start, it.endInclusive) },
                valueRange = 0f..durS,
                onValueChangeFinished = vm::rangeFinished,
            )
            val len = range.endInclusive - range.start
            Text("Length ${fmtTime(len)}, about ${fmtBytes(t.estimateBytes)} to download")
            Text(
                "The cut is lossless, so the start snaps back to the previous keyframe (the left picture shows where it begins).",
                fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::downloadTrim, enabled = len >= 0.5f) { Text("Download trimmed") }
                OutlinedButton(onClick = vm::downloadFull) { Text("Download full") }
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
        Text("OsmoOffload", style = MaterialTheme.typography.titleLarge)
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = vm::selectNew, enabled = !s.busy) { Text("Select new") }
                        OutlinedButton(onClick = vm::selectNone, enabled = !s.busy) { Text("None") }
                        Button(onClick = vm::downloadSelected, enabled = !s.busy && s.files.any { it.selected }) {
                            Text("Download")
                        }
                    }
                }
                itemsIndexed(s.files) { i, row ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !s.busy) { vm.toggle(i) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = row.selected, onCheckedChange = { vm.toggle(i) }, enabled = !s.busy)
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
                        TextButton(onClick = { vm.openTrim(row.rec) }, enabled = !s.busy) { Text("Trim") }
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
