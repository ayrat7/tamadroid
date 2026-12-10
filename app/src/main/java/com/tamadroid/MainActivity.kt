package com.tamadroid

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.zip.CRC32
import kotlin.concurrent.thread

data class LcdTheme(val name: String, val bg: Color, val px: Color, val body: Color)

val THEMES = listOf(
    LcdTheme("Классика", Color(0xFFA9B59B), Color(0xFF1F2619), Color(0xFFA77486)),
    LcdTheme("Тёмная", Color(0xFF17171B), Color(0xFFE4E4E4), Color(0xFF34343C)),
    LcdTheme("Синяя", Color(0xFF3A68D6), Color(0xFF0B1642), Color(0xFF465C8C)),
    LcdTheme("Янтарь", Color(0xFF1E1500), Color(0xFFFFB300), Color(0xFF6A4B22)),
)
val ICONS = listOf("🍴", "💡", "🎾", "💉", "🛁", "📊", "📢", "⚠️")
val SHOCKS = listOf(
    "Искра в RAM", "Мусор на LCD", "Сбой регистров", "Скачок PC",
    "Стирание куска RAM", "Глюки шины/чтения", "Короткое замыкание (всё)"
)
val OPCODES = listOf("E0E", "E90", "E0F", "E80", "E08", "F80", "F81", "E01")

class MainActivity : ComponentActivity() {
    companion object { var booted = false; @Volatile var mute = false; @Volatile var background = false }

    private val prefs by lazy { getSharedPreferences("tama", MODE_PRIVATE) }
    private var romCrc by mutableStateOf<Long?>(null)

    private fun msg(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun read(u: Uri) = runCatching { contentResolver.openInputStream(u)?.use { it.readBytes() } }.getOrNull()
    private fun file(n: String) = File(filesDir, n)

    private val pickRom = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { read(it) }?.let { installRom(it, true) }
    }
    private val exportDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u ->
        val s = Native.saveState()
        if (u != null && s != null) { contentResolver.openOutputStream(u)?.use { it.write(s) }; msg("Экспортировано") }
    }
    private val importDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { read(it) }?.let { msg(if (Native.loadState(it)) "Состояние подменено" else "Файл не подходит") }
    }

    private fun installRom(b: ByteArray, persist: Boolean) {
        if (!Native.loadRom(b)) { msg("Нужен дамп ROM на 12288 байт"); return }
        if (persist) { file("rom.bin").writeBytes(b); file("auto.sav").delete() }
        romCrc = CRC32().apply { update(b) }.value
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mute = prefs.getBoolean("mute", false)
        Native.start()
        if (!booted) {
            booted = true
            Native.setSpeed(prefs.getFloat("speed", 1f))
            if (file("rom.bin").exists()) {
                installRom(file("rom.bin").readBytes(), false)
                if (file("auto.sav").exists()) Native.loadState(file("auto.sav").readBytes())
            }
            startBeeper()
        } else if (file("rom.bin").exists()) {
            romCrc = CRC32().apply { update(file("rom.bin").readBytes()) }.value
        }
        setContent { App() }
    }

    override fun onStart() { super.onStart(); background = false }
    override fun onStop() {
        super.onStop(); background = true
        Native.saveState()?.let { file("auto.sav").writeBytes(it) }
    }

    @Suppress("DEPRECATION")
    private fun startBeeper() = thread(isDaemon = true, name = "beeper") {
        val rate = 22050
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 2048), AudioTrack.MODE_STREAM)
        track.play()
        val buf = ShortArray(256); var ph = 0.0
        val HI: Short = 5000; val LO: Short = -5000
        while (true) {
            val f = if (mute || background) 0 else Native.soundFreq()
            if (f <= 0) buf.fill(0) else {
                val step = f / 10.0 / rate
                for (i in buf.indices) { ph += step; if (ph >= 1) ph -= 1; buf[i] = if (ph < 0.5) HI else LO }
            }
            track.write(buf, 0, buf.size)
        }
    }

    @Composable
    fun App() {
        val scope = rememberCoroutineScope()
        var theme by remember { mutableIntStateOf(prefs.getInt("theme", 0)) }
        var raw by remember { mutableStateOf(prefs.getBoolean("raw", false)) }
        var power by remember { mutableStateOf(true) }
        var paused by remember { mutableStateOf(false) }
        var speed by remember { mutableFloatStateOf(prefs.getFloat("speed", 1f)) }
        var muted by remember { mutableStateOf(mute) }
        var strength by remember { mutableFloatStateOf(30f) }
        var romAddr by remember { mutableStateOf("100") }
        var romWord by remember { mutableStateOf("000") }
        var ramAddr by remember { mutableStateOf("000") }
        var ramVal by remember { mutableStateOf("0") }
        var frame by remember { mutableStateOf<ByteArray?>(null) }
        var pc by remember { mutableIntStateOf(0) }
        var peek by remember { mutableIntStateOf(-1) }
        var romCur by remember { mutableIntStateOf(-1) }
        val ramA by rememberUpdatedState(ramAddr.trim().toIntOrNull(16) ?: -1)
        val romA by rememberUpdatedState(romAddr.trim().toIntOrNull(16) ?: -1)

        LaunchedEffect(raw) {
            while (true) {
                val b = ByteArray(if (raw) 640 else 520)
                frame = if (if (raw) Native.rawLcd(b) else Native.frame(b)) b else null
                pc = Native.pc(); peek = Native.peek(ramA); romCur = Native.romRead(romA)
                delay(33)
            }
        }
        val t = THEMES[theme]
        val mono = FontFamily.Monospace

        MaterialTheme(colorScheme = darkColorScheme()) {
            val drawer = rememberDrawerState(DrawerValue.Closed)
            ModalNavigationDrawer(drawerState = drawer, drawerContent = {
                ModalDrawerSheet {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("TamaDroid", fontSize = 30.sp)
                        Button({ pickRom.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text("Вставить ROM (дамп)") }
                        Text(romCrc?.let { "ROM: %08X   PC=%04X".format(it, pc) } ?: "ROM не вставлен", fontFamily = mono)

                        Section("Питание")
                        SwitchRow("Включено", power) { power = it; Native.setPower(it) }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton({ paused = !paused; Native.setPaused(paused) }, Modifier.weight(1f)) {
                                Text(if (paused) "Продолжить" else "Пауза")
                            }
                            OutlinedButton({ Native.reset(); msg("Сброс, RAM сохранена") }, Modifier.weight(1f)) { Text("Сброс (RAM цела)") }
                        }
                        OutlinedButton({ Native.coldStart(); msg("Холодный старт") }, Modifier.fillMaxWidth()) {
                            Text("Холодный старт (RAM=0, патчи сброшены)")
                        }
                        Text("Скорость ×%.2f".format(speed), fontSize = 20.sp)
                        Slider(speed, { speed = it; Native.setSpeed(it) }, valueRange = 0.25f..8f,
                            onValueChangeFinished = { prefs.edit().putFloat("speed", speed).apply() })
                        SwitchRow("Без звука", muted) { muted = it; mute = it; prefs.edit().putBoolean("mute", it).apply() }

                        Section("Сохранения")
                        for (n in 1..3) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Слот $n", Modifier.weight(1f), fontSize = 20.sp)
                            OutlinedButton({ Native.saveState()?.let { file("slot$n.sav").writeBytes(it); msg("Слот $n сохранён") } }) { Text("Save") }
                            Spacer(Modifier.width(10.dp))
                            OutlinedButton({
                                val f = file("slot$n.sav")
                                msg(if (f.exists() && Native.loadState(f.readBytes())) "Слот $n загружен" else "Слот $n пуст")
                            }) { Text("Load") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton({ exportDoc.launch("tama_state.sav") }, Modifier.weight(1f)) { Text("Экспорт") }
                            OutlinedButton({ importDoc.launch(arrayOf("*/*")) }, Modifier.weight(1f)) { Text("Импорт/подмена") }
                        }

                        Section("Шок (электрический)")
                        Text("Сила: ${strength.toInt()}%", fontSize = 20.sp)
                        Slider(strength, { strength = it }, valueRange = 0f..100f)
                        SHOCKS.forEachIndexed { i, s ->
                            FilledTonalButton({ Native.shock(i, strength.toInt()) }, Modifier.fillMaxWidth()) { Text(s) }
                        }

                        Section("Прошивка (до перезапуска)")
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(romAddr, { romAddr = it.take(4) }, Modifier.weight(1f), label = { Text("адрес hex") }, singleLine = true)
                            OutlinedTextField(romWord, { romWord = it.take(3) }, Modifier.weight(1f), label = { Text("слово hex") }, singleLine = true)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            OPCODES.forEach { op -> Text(op, fontFamily = mono, modifier = Modifier.clickable { romWord = op }.padding(4.dp)) }
                        }
                        if (romCur >= 0) Text("сейчас там: %03X".format(romCur), fontFamily = mono, color = Color.Gray)
                        Button({
                            val a = romAddr.trim().toIntOrNull(16); val w = romWord.trim().toIntOrNull(16)
                            msg(if (a != null && w != null && Native.romWrite(a, w)) "ROM[%04X] = %03X".format(a, w) else "Адрес 0000–17FF, слово 000–FFF")
                        }, Modifier.fillMaxWidth()) { Text("Записать слово в ROM") }

                        Section("RAM / регистры I/O")
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(ramAddr, { ramAddr = it.take(3) }, Modifier.weight(1f), label = { Text("адрес hex") }, singleLine = true)
                            OutlinedTextField(ramVal, { ramVal = it.take(1) }, Modifier.weight(1f), label = { Text("ниббл") }, singleLine = true)
                        }
                        Text("[%s] = %s".format(ramAddr.uppercase(), if (peek >= 0) "%X".format(peek) else "—"), fontFamily = mono, fontSize = 22.sp)
                        Button({
                            val a = ramAddr.trim().toIntOrNull(16); val v = ramVal.trim().toIntOrNull(16)
                            msg(if (a != null && v != null && Native.poke(a, v)) "Записано" else "Адрес: 000–27F, E00–E4F, E80–ECF, F00–F7F")
                        }, Modifier.fillMaxWidth()) { Text("Записать ниббл") }

                        Section("Интерфейс")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            THEMES.forEachIndexed { i, th ->
                                val pick = { theme = i; prefs.edit().putInt("theme", i).apply() }
                                if (i == theme) FilledTonalButton(pick) { Text(th.name) } else OutlinedButton(pick) { Text(th.name) }
                            }
                        }
                        SwitchRow("Сырой LCD 40×16", raw) { raw = it; prefs.edit().putBoolean("raw", it).apply() }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }) {
                Box(Modifier.fillMaxSize().background(Color(0xFF141217))) {
                    Device(frame, raw, t, romCrc != null)
                    TextButton({ scope.launch { drawer.open() } }, Modifier.padding(top = 32.dp, start = 8.dp)) {
                        Text("☰", fontSize = 28.sp, color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
fun Section(title: String) {
    HorizontalDivider(Modifier.padding(top = 8.dp))
    Text(title, color = MaterialTheme.colorScheme.primary, fontSize = 20.sp)
}

@Composable
fun SwitchRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 20.sp)
        Switch(value, onChange)
    }

@Composable
fun Device(frame: ByteArray?, raw: Boolean, t: LcdTheme, hasRom: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(0.8f).background(t.body, RoundedCornerShape(percent = 46)),
            contentAlignment = Alignment.Center
        ) {
            Column(Modifier.fillMaxWidth(0.72f), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.fillMaxWidth().background(t.bg, RoundedCornerShape(14.dp)).padding(10.dp)) {
                    if (!raw) IconRow(frame, 0)
                    val cols = if (raw) 40 else 32
                    Canvas(Modifier.fillMaxWidth().aspectRatio(cols / 16f).padding(vertical = 4.dp)) {
                        val c = size.width / cols
                        for (y in 0 until 16) for (x in 0 until cols) {
                            val on = frame != null && frame[y * cols + x].toInt() != 0
                            drawRect(
                                if (on) t.px else t.px.copy(alpha = 0.06f),
                                Offset(x * c + c * 0.06f, y * c + c * 0.06f), Size(c * 0.88f, c * 0.88f)
                            )
                        }
                    }
                    if (!raw) IconRow(frame, 4)
                }
                if (!hasRom) Text("Вставьте ROM в меню ☰", color = Color.White, modifier = Modifier.padding(top = 10.dp))
                Spacer(Modifier.height(26.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    listOf("A", "B", "C").forEachIndexed { i, l ->
                        Box(
                            Modifier.size(50.dp).background(Color(0xFFEDE6D6), CircleShape).pointerInput(i) {
                                detectTapGestures(onPress = {
                                    Native.button(i, true); tryAwaitRelease(); Native.button(i, false)
                                })
                            },
                            contentAlignment = Alignment.Center
                        ) { Text(l, color = Color(0xFF5A4A50), fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}

@Composable
fun IconRow(f: ByteArray?, start: Int) =
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        for (i in start until start + 4) {
            val on = f != null && f[512 + i].toInt() != 0
            Text(ICONS[i], fontSize = 18.sp, modifier = Modifier.alpha(if (on) 1f else 0.15f))
        }
    }
