package com.osmooffload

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
                        Column {
                            Text(row.rec.name)
                            Text(
                                fmtBytes(row.rec.size) + if (row.onPhone) "  -  already on phone" else "",
                                fontSize = 12.sp,
                            )
                        }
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
