package com.boat

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.OutputStream
import java.util.UUID
import kotlin.math.*

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private data class BtDev(val name: String, val address: String)

private val MetalBrush = Brush.verticalGradient(
    listOf(Color(0xFFF8FAFC), Color(0xFFCBD5E1), Color(0xFF64748B), Color(0xFFE2E8F0))
)
private val MetalHBrush = Brush.horizontalGradient(
    listOf(Color(0xFF7B828D), Color(0xFFF1F5F9), Color(0xFFAEB6C2), Color(0xFF5A616B))
)

class MainActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: BluetoothSocket? = null
    private var out: OutputStream? = null

    private var statusText by mutableStateOf("Disconnected")
    private var connected by mutableStateOf(false)
    private var deviceName by mutableStateOf("ESP32")
    private var permCallback: ((Boolean) -> Unit)? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            permCallback?.invoke(res.values.all { it })
        }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
        val prefs = getSharedPreferences("boat_prefs", Context.MODE_PRIVATE)

        setContent {
            var powerOn by remember { mutableStateOf(true) }
            var throttle by remember { mutableFloatStateOf(0f) }
            var steerDeg by remember { mutableFloatStateOf(0f) }
            var lastTx by remember { mutableStateOf("F00C00") }

            var txDelay by remember { mutableLongStateOf(prefs.getLong("tx_delay", 80L).coerceIn(40L, 250L)) }
            var autoCenter by remember { mutableStateOf(prefs.getBoolean("auto_center", true)) }
            var autoReconnect by remember { mutableStateOf(prefs.getBoolean("auto_reconnect", true)) }
            var bgUri by remember { mutableStateOf(prefs.getString("bg_uri", null)) }
            var lastAddr by remember { mutableStateOf(prefs.getString("last_addr", null)) }

            var showSettings by remember { mutableStateOf(false) }
            var showPicker by remember { mutableStateOf(false) }
            var btOn by remember { mutableStateOf(false) }
            var devices by remember { mutableStateOf<List<BtDev>>(emptyList()) }

            val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                btOn = isBtEnabled()
                if (btOn && hasBtPerm()) devices = pairedList()
            }

            val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
                if (uri != null) {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                    bgUri = uri.toString()
                    prefs.edit().putString("bg_uri", bgUri).apply()
                }
            }

            val bgBitmap = remember(bgUri) {
                bgUri?.let {
                    try { contentResolver.openInputStream(Uri.parse(it))?.use { s -> BitmapFactory.decodeStream(s)?.asImageBitmap() } }
                    catch (_: Exception) { null }
                }
            }

            LaunchedEffect(Unit) {
                btOn = isBtEnabled()
                requestBtPerms { ok -> if (ok && isBtEnabled()) devices = pairedList() }
                if (btOn && hasBtPerm()) devices = pairedList()
            }

            LaunchedEffect(autoReconnect, lastAddr) {
                while (isActive) {
                    delay(4000L)
                    val addr = lastAddr
                    if (autoReconnect && !connected && !addr.isNullOrBlank() && isBtEnabled() && hasBtPerm()) {
                        connectBt(addr, prefs)
                    }
                }
            }

            val expoT = remember(throttle) { applyExpo(throttle) }
            val pkt = remember(powerOn, expoT, steerDeg) {
                if (!powerOn) "F00C00" else makePacket(expoT, steerDeg)
            }

            LaunchedEffect(connected, pkt, txDelay) {
                lastTx = pkt
                if (!connected) return@LaunchedEffect
                while (isActive) {
                    sendBt(pkt)
                    delay(txDelay)
                }
            }

            val fVal = (abs(expoT) * 99f).roundToInt().coerceIn(0, 99)
            val fb = if (throttle >= 0f) "F" else "B"
            val sVal = ((abs(steerDeg) / 60f) * 60f).roundToInt().coerceIn(0, 60)
            val lr = when {
                sVal == 0 -> "C"
                steerDeg > 0f -> "R"
                else -> "L"
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Color(0xFF1E3A5F), Color(0xFF0A192F))))
            ) {
                if (bgBitmap != null) {
                    Image(bgBitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
                }

                if (showSettings) {
                    SettingsScreen(
                        hasPhoto = !bgUri.isNullOrBlank(),
                        txDelay = txDelay,
                        autoCenter = autoCenter,
                        autoReconnect = autoReconnect,
                        onPickPhoto = { pickPhoto.launch("image/*") },
                        onRemovePhoto = { bgUri = null; prefs.edit().remove("bg_uri").apply() },
                        onDelayChange = { txDelay = it },
                        onAutoCenterChange = { autoCenter = it },
                        onAutoReconnectChange = { autoReconnect = it },
                        onBack = {
                            prefs.edit()
                                .putLong("tx_delay", txDelay)
                                .putBoolean("auto_center", autoCenter)
                                .putBoolean("auto_reconnect", autoReconnect)
                                .apply()
                            showSettings = false
                        }
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .width(124.dp).fillMaxHeight()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF1A2533).copy(alpha = 0.75f))
                                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(18.dp))
                                .padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MetalToggle(powerOn) {
                                    powerOn = it
                                    if (!it) { throttle = 0f; steerDeg = 0f; sendBt("F00C00") }
                                }
                                Text("PWR", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(8.dp))
                            ThrottleBar(throttle, { if (powerOn) throttle = it }, Modifier.fillMaxWidth().weight(1f))
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f).fillMaxHeight()
                                .clip(RoundedCornerShape(22.dp))
                                .background(Color(0xFF1A2533).copy(alpha = 0.72f))
                                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(22.dp))
                                .padding(18.dp),
                            verticalArrangement = Arrangement.SpaceBetween,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val c = if (connected) Color(0xFF22C55E) else Color(0xFFEF4444)
                                    Text(
                                        statusText, color = c, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(c.copy(alpha = 0.16f)).border(1.dp, c, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                    Text(deviceName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF0B131E).copy(alpha = 0.85f)).padding(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("LIVE: $fb${fVal.toString().padStart(2, '0')} | $lr${sVal.toString().padStart(2, '0')}", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                    Text(if (connected) "TX ON" else "PREVIEW", color = if (connected) Color(0xFF22C55E) else Color(0xFFFBBF24), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.06f))
                                    .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(14.dp))
                                    .clickable {
                                        btOn = isBtEnabled()
                                        if (btOn && hasBtPerm()) devices = pairedList()
                                        showPicker = true
                                    }
                                    .padding(14.dp)
                            ) {
                                Text(
                                    text = if (devices.isEmpty()) "Paired Devices (Tap to open)" else "Paired: " + devices.take(3).joinToString(", ") { it.name },
                                    color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("STEER: $lr", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Text("TX: $lastTx", color = Color.White.copy(alpha = 0.9f), fontSize = 15.sp)
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        btOn = isBtEnabled()
                                        if (!btOn) enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                        else if (!hasBtPerm()) requestBtPerms { if (it) { devices = pairedList(); showPicker = true } }
                                        else { devices = pairedList(); showPicker = true }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5B50C6)),
                                    modifier = Modifier.weight(1f).height(46.dp)
                                ) { Text("CONNECT", fontWeight = FontWeight.Bold) }

                                Button(
                                    onClick = { throttle = 0f; steerDeg = 0f; sendBt("F00C00"); disconnect(); connected = false; statusText = "Disconnected" },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                                    modifier = Modifier.weight(0.8f).height(46.dp)
                                ) { Text("STOP", fontWeight = FontWeight.Bold) }

                                Box(
                                    modifier = Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(50)).background(MetalBrush).clickable { showSettings = true },
                                    contentAlignment = Alignment.Center
                                ) { Text("SETTINGS", color = Color(0xFF111827), fontWeight = FontWeight.Bold) }
                            }
                        }

                        MetalWheel(steerDeg, autoCenter, { if (powerOn) steerDeg = it.coerceIn(-60f, 60f) }, Modifier.size(236.dp))
                    }
                }
            }

            if (showPicker) {
                ModalBottomSheet(onDismissRequest = { showPicker = false }, containerColor = Color(0xFF16202D), contentColor = Color.White) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Paired Bluetooth Devices", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        if (!btOn) {
                            Button(onClick = { enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }) { Text("Turn On Bluetooth") }
                        } else if (devices.isEmpty()) {
                            Text("No paired devices found.")
                        } else {
                            devices.forEach { d ->
                                Button(
                                    onClick = { lastAddr = d.address; deviceName = d.name; showPicker = false; connectBt(d.address, prefs) },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("${d.name} (${d.address})") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hasBtPerm() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun requestBtPerms(cb: (Boolean) -> Unit) {
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else listOf(Manifest.permission.BLUETOOTH)
        val missing = list.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) cb(true) else { permCallback = cb; permLauncher.launch(missing.toTypedArray()) }
    }

    private fun isBtEnabled() = try { getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true } catch (_: Exception) { false }

    @SuppressLint("MissingPermission")
    private fun pairedList(): List<BtDev> {
        if (!hasBtPerm()) return emptyList()
        return try {
            val ad = getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
            if (!ad.isEnabled) return emptyList()
            ad.bondedDevices?.map { BtDev(it.name ?: "Device", it.address) }?.sortedBy { it.name.lowercase() }.orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    @SuppressLint("MissingPermission")
    private fun connectBt(addr: String, prefs: android.content.SharedPreferences) {
        if (!hasBtPerm()) return
        scope.launch {
            withContext(Dispatchers.Main) { statusText = "Connecting..."; connected = false }
            try {
                disconnect()
                val ad = getSystemService(BluetoothManager::class.java)?.adapter ?: return@launch
                val dev = ad.getRemoteDevice(addr)
                val sock = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                ad.cancelDiscovery()
                sock.connect()
                socket = sock; out = sock.outputStream
                prefs.edit().putString("last_addr", addr).apply()
                withContext(Dispatchers.Main) { deviceName = dev.name ?: "ESP32"; connected = true; statusText = "Connected" }
            } catch (_: Exception) {
                disconnect()
                withContext(Dispatchers.Main) { connected = false; statusText = "Disconnected" }
            }
        }
    }

    private fun sendBt(pkt: String) {
        scope.launch {
            try { out?.write("$pkt\n".toByteArray(Charsets.US_ASCII)); out?.flush() }
            catch (_: Exception) { disconnect(); withContext(Dispatchers.Main) { connected = false; statusText = "Disconnected" } }
        }
    }

    private fun disconnect() {
        try { out?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        out = null; socket = null
    }

    override fun onDestroy() {
        sendBt("F00C00"); disconnect(); scope.cancel(); super.onDestroy()
    }
}

@Composable
private fun SettingsScreen(
    hasPhoto: Boolean, txDelay: Long, autoCenter: Boolean, autoReconnect: Boolean,
    onPickPhoto: () -> Unit, onRemovePhoto: () -> Unit, onDelayChange: (Long) -> Unit,
    onAutoCenterChange: (Boolean) -> Unit, onAutoReconnectChange: (Boolean) -> Unit, onBack: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0E1722)).systemBarsPadding().padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("SETTINGS", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Button(onClick = onBack) { Text("SAVE & BACK") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onPickPhoto, border = BorderStroke(1.dp, Color.White)) { Text("Custom Photo", color = Color.White) }
            if (hasPhoto) OutlinedButton(onClick = onRemovePhoto, border = BorderStroke(1.dp, Color.Red)) { Text("Remove Photo", color = Color.White) }
        }
        Text("TX Delay: ${txDelay} ms", color = Color.White)
        Slider(txDelay.toFloat(), { onDelayChange(((it / 10f).roundToInt() * 10L).coerceIn(40L, 250L)) }, valueRange = 40f..250f)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Auto-Center", color = Color.White); Switch(autoCenter, onAutoCenterChange) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Auto-Reconnect", color = Color.White); Switch(autoReconnect, onAutoReconnectChange) }
    }
}

private fun applyExpo(raw: Float): Float {
    val c = raw.coerceIn(-1f, 1f)
    val m = abs(c).toDouble().pow(1.3).toFloat()
    return if (c >= 0f) m else -m
}

private fun makePacket(throttle: Float, steerDeg: Float): String {
    val t = (abs(throttle) * 99f).roundToInt().coerceIn(0, 99)
    val s = ((abs(steerDeg) / 60f) * 60f).roundToInt().coerceIn(0, 60)
    val fb = if (throttle >= 0f) 'F' else 'B'
    val lr = when { s == 0 -> 'C'; steerDeg > 0f -> 'R'; else -> 'L' }
    return "$fb${t.toString().padStart(2, '0')}$lr${s.toString().padStart(2, '0')}"
}

@Composable
private fun MetalToggle(checked: Boolean, onChange: (Boolean) -> Unit) {
    Box(
        modifier = Modifier.size(40.dp).shadow(4.dp, CircleShape).clip(CircleShape).background(MetalBrush).clickable { onChange(!checked) },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.offset(y = if (checked) (-5).dp else 5.dp).width(9.dp).height(16.dp).clip(RoundedCornerShape(4.dp)).background(MetalHBrush))
    }
}

@Composable
private fun ThrottleBar(value: Float, onChange: (Float) -> Unit, modifier: Modifier) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier.pointerInput(Unit) {
        detectDragGestures { ch, _ -> ch.consume(); onChange((1f - (ch.position.y / size.height.coerceAtLeast(1)) * 2f).coerceIn(-1f, 1f)) }
    }) {
        val yPx = ((1f - value) / 2f) * with(density) { maxHeight.toPx() }
        Box(Modifier.width(12.dp).fillMaxHeight().align(Alignment.Center).clip(RoundedCornerShape(6.dp)).background(Color(0xFF0B131E)))
        Box(
            modifier = Modifier
                .offset(y = with(density) { (yPx - 20.dp.toPx()).toDp() }.coerceIn(0.dp, (maxHeight - 40.dp).coerceAtLeast(0.dp)))
                .fillMaxWidth().height(40.dp).clip(RoundedCornerShape(10.dp)).background(MetalBrush),
            contentAlignment = Alignment.Center
        ) { Text("${(value * 100).roundToInt()}%", color = Color(0xFF111827), fontWeight = FontWeight.ExtraBold) }
    }
}

@Composable
private fun MetalWheel(angleDeg: Float, autoCenter: Boolean, onChange: (Float) -> Unit, modifier: Modifier) {
    var dragging by remember { mutableStateOf(false) }
    val curAngle by rememberUpdatedState(angleDeg)
    val curOnChange by rememberUpdatedState(onChange)

    LaunchedEffect(dragging, autoCenter) {
        if (!dragging && autoCenter) {
            while (abs(curAngle) > 0.8f) { curOnChange(curAngle * 0.72f); delay(16L) }
            curOnChange(0f)
        }
    }

    Canvas(modifier.pointerInput(Unit) {
        var prevDeg: Float? = null
        detectDragGestures(
            onDragStart = { dragging = true; val c = Offset(size.width / 2f, size.height / 2f); prevDeg = Math.toDegrees(atan2((it.y - c.y).toDouble(), (it.x - c.x).toDouble())).toFloat() },
            onDragEnd = { prevDeg = null; dragging = false },
            onDragCancel = { prevDeg = null; dragging = false }
        ) { ch, _ ->
            ch.consume()
            val c = Offset(size.width / 2f, size.height / 2f)
            val now = Math.toDegrees(atan2((ch.position.y - c.y).toDouble(), (ch.position.x - c.x).toDouble())).toFloat()
            prevDeg?.let { p ->
                var d = now - p; if (d > 180f) d -= 360f; if (d < -180f) d += 360f
                curOnChange((curAngle + d).coerceIn(-60f, 60f))
            }
            prevDeg = now
        }
    }) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension / 2f - 14f
        drawCircle(Color(0xFF101823).copy(alpha = 0.85f), r - 16f, c)
        drawCircle(Brush.sweepGradient(listOf(Color(0xFF475569), Color(0xFFF1F5F9), Color(0xFF64748B), Color(0xFF475569))), r, c, style = Stroke(32f))
        for (i in 0 until 8) {
            val a = i * 45.0 * PI / 180.0
            drawCircle(Color(0xFFE2E8F0), 5f, Offset(c.x + (r * cos(a)).toFloat(), c.y + (r * sin(a)).toFloat()))
        }
        listOf(angleDeg - 90f, angleDeg + 150f, angleDeg + 30f).forEach { deg ->
            val a = deg * PI / 180.0
            drawLine(MetalBrush, c, Offset(c.x + ((r - 14f) * cos(a)).toFloat(), c.y + ((r - 14f) * sin(a)).toFloat()), strokeWidth = 34f, cap = StrokeCap.Butt)
        }
        drawCircle(MetalBrush, 38f, c)
    }
}
