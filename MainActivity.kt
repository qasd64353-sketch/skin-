package com.pro.recorder

import android.Manifest
import android.content.*
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

data class Item(val uri: Uri, val name: String, val info: String, val mime: String, val date: Long)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF4F7CFF),
                secondary = Color(0xFF8B5CF6), background = Color(0xFF05070F))) {
                Surface(Modifier.fillMaxSize()) { Dashboard() }
            }
        }
    }

    private fun library(): List<Item> = listOf(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).flatMap { base ->
        val list = mutableListOf<Item>()
        val timed = base != MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val cols = mutableListOf("_id", "_display_name", "_size", "mime_type", "date_added")
        if (timed) cols.add("duration")
        contentResolver.query(base, cols.toTypedArray(), "relative_path LIKE ?",
            arrayOf("%ProScreenRecorder%"), null)?.use { c ->
            while (c.moveToNext()) {
                val length = if (timed) " • " + clock(c.getLong(5)) else ""
                list.add(Item(ContentUris.withAppendedId(base, c.getLong(0)), c.getString(1),
                    "%.1f MB".format(c.getLong(2) / 1048576.0) + length, c.getString(3), c.getLong(4)))
            }
        }
        list
    }.sortedByDescending { it.date }

    private fun clock(ms: Long) = "%02d:%02d".format(ms / 60000, ms / 1000 % 60)

    @Composable
    private fun Dashboard() {
        var mode by remember { mutableStateOf(Mode.SCREEN_AUDIO) }
        var mic by remember { mutableStateOf(true) }
        var res by remember { mutableIntStateOf(1080) }
        var fps by remember { mutableIntStateOf(30) }
        var wait by remember { mutableIntStateOf(3) }
        var time by remember { mutableLongStateOf(0L) }
        var items by remember { mutableStateOf(emptyList<Item>()) }
        val idle = Rec.state == State.IDLE

        LaunchedEffect(Rec.state) {
            items = library()
            do { time = Rec.elapsed(); delay(500) } while (Rec.state != State.IDLE)
        }

        fun useMic() = mode == Mode.AUDIO || (mode == Mode.SCREEN_AUDIO && mic &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == 0)
        fun launch(code: Int = 0, data: Intent? = null) {
            startForegroundService(Intent(this, RecorderService::class.java).setAction("start")
                .putExtra("mode", mode.name).putExtra("mic", useMic()).putExtra("res", res)
                .putExtra("fps", fps).putExtra("delay", wait).putExtra("code", code).putExtra("data", data))
            if (mode != Mode.AUDIO) moveTaskToBack(true)
        }
        val consent = rememberLauncherForActivityResult(StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) launch(it.resultCode, it.data)
        }
        val permissions = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
            if (mode == Mode.AUDIO) { if (useMic() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == 0) launch() }
            else consent.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        }
        fun send(a: String) { startService(Intent(this, RecorderService::class.java).setAction(a)) }

        LazyColumn(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(androidx.compose.ui.res.painterResource(R.drawable.logo), "Logo")
                    Text("  PRO SCREEN RECORDER", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                }
            }
            items(listOf(Mode.SCREEN_AUDIO to "Screen + Mic", Mode.VIDEO to "Video Only",
                Mode.AUDIO to "Audio Only", Mode.SHOT to "Screenshot").chunked(2)) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { (m, label) ->
                        val colors = if (mode == m) listOf(Color(0xFF4F7CFF), Color(0xFF8B5CF6))
                            else listOf(Color(0xFF111A33), Color(0xFF111A33))
                        Box(Modifier.weight(1f).height(90.dp)
                            .background(Brush.linearGradient(colors), RoundedCornerShape(20.dp))
                            .clickable(enabled = idle) { mode = m }, Alignment.Center) {
                            Text(label, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(clock(time), fontSize = 48.sp)
                    Text(when (Rec.state) { State.IDLE -> "Ready"; State.COUNTDOWN -> "Starting…"
                        State.RECORDING -> "● RECORDING"; State.PAUSED -> "Paused" },
                        color = if (idle) Color.Gray else Color.Red)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = idle, onClick = {
                            val p = mutableListOf<String>()
                            if (mode == Mode.AUDIO || (mode == Mode.SCREEN_AUDIO && mic)) p.add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
                            permissions.launch(p.toTypedArray())
                        }) { Text(if (mode == Mode.SHOT) "Capture" else "Start") }
                        if (Rec.state == State.RECORDING) OutlinedButton({ send("pause") }) { Text("Pause") }
                        if (Rec.state == State.PAUSED) OutlinedButton({ send("resume") }) { Text("Resume") }
                        Button(enabled = !idle, onClick = { send("stop") }) { Text("Stop") }
                    }
                }
            }
            item {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Microphone  "); Switch(mic, { mic = it }, enabled = idle)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip({ res = if (res == 720) 1080 else 720 }, { Text("${res}p") })
                        AssistChip({ fps = if (fps == 30) 60 else 30 }, { Text("$fps FPS") })
                        AssistChip({ wait = if (wait == 3) 5 else if (wait == 5) 10 else 3 }, { Text("${wait}s delay") })
                    }
                    val free = StatFs(Environment.getDataDirectory().path).availableBytes / 1e9
                    Text("Free storage: %.1f GB".format(free))
                    Text("Recent recordings", fontWeight = FontWeight.Bold)
                }
            }
            items(items) { file ->
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(file.name)
                        Text(file.info, color = Color.Gray)
                        Row {
                            fun open(i: Intent) = runCatching { startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                            TextButton({ open(Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, file.mime)) }) { Text("Open") }
                            TextButton({ open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(file.mime)
                                .putExtra(Intent.EXTRA_STREAM, file.uri).apply { clipData = ClipData.newRawUri("", file.uri) }, "Share")) }) { Text("Share") }
                            TextButton({ runCatching { contentResolver.delete(file.uri, null, null) }; items = library() }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
}
