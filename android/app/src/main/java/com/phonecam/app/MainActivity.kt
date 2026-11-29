package com.phonecam.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : ComponentActivity() {
    private lateinit var controller: CameraController
    private var hasPermission by mutableStateOf(false)
    private var dimmed by mutableStateOf(false)

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasPermission = granted
            if (granted) controller.start()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        controller = CameraController(this, this, previewView)
        controller.installTapToFocus()

        hasPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (hasPermission) controller.start() else requestPermission.launch(Manifest.permission.CAMERA)

        setContent {
            PhoneCamTheme {
                if (!hasPermission) PermissionScreen { requestPermission.launch(Manifest.permission.CAMERA) }
                else CameraScreen(controller, dimmed) { setDim(it) }
            }
        }
    }

    private fun setDim(on: Boolean) {
        dimmed = on
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.onRotationChanged()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.release()
    }
}

// ====================================================================== theme
private val Accent = Color(0xFF7C9CFF)
private val Live = Color(0xFF34D399)
private val Waiting = Color(0xFFFBBF24)
private val Glass = Color(0xB3121218)

@Composable
fun PhoneCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color(0xFF0B1020),
            secondary = Color(0xFF9AA5C4),
            surface = Color(0xFF15161C),
            surfaceContainerLow = Color(0xFF1A1B22),
            surfaceContainer = Color(0xFF1E2028),
            surfaceContainerHigh = Color(0xFF252733),
            background = Color(0xFF0D0E12),
        ),
        content = content,
    )
}

// ====================================================================== screens
@Composable
fun PermissionScreen(onRequest: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Rounded.Videocam, null, Modifier.size(72.dp), tint = Accent)
        Spacer(Modifier.height(16.dp))
        Text("PhoneCam", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("Allow camera access to use your phone as a PC webcam.",
            color = MaterialTheme.colorScheme.secondary)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequest) { Text("Allow camera") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScreen(c: CameraController, dimmed: Boolean, onDim: (Boolean) -> Unit) {
    var showSettings by remember { mutableStateOf(false) }
    var showWifi by remember { mutableStateOf(false) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { boxSize = it }) {
        AndroidView({ c.previewView }, Modifier.fillMaxSize())

        // Focus ring where the user tapped
        c.focusPoint?.let { (fx, fy) ->
            val density = LocalDensity.current
            val anim by animateFloatAsState(1f, label = "ring")
            with(density) {
                Box(
                    Modifier
                        .offset((fx * boxSize.width).toDp() - 36.dp, (fy * boxSize.height).toDp() - 36.dp)
                        .size(72.dp).scale(anim)
                        .border(2.dp, Color.White, CircleShape)
                )
            }
        }

        // Top bar
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(c)
            Spacer(Modifier.weight(1f))
            RoundIcon(Icons.Rounded.Wifi, "Connect over Wi-Fi", active = c.wifiMode) { showWifi = true }
            Spacer(Modifier.width(8.dp))
            RoundIcon(Icons.Rounded.DarkMode, "Dim screen") { onDim(true) }
        }

        c.error?.let {
            Text(it, Modifier.align(Alignment.Center).background(Glass, RoundedCornerShape(12.dp)).padding(12.dp),
                color = Color.White)
        }

        // Bottom controls
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                .navigationBarsPadding().padding(top = 32.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (c.caps.evSupported && !c.settings.manualExposure) {
                QuickBrightness(c)
                Spacer(Modifier.height(12.dp))
            }
            LensSelector(c)
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundIcon(
                    if (c.settings.torch) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                    "Flashlight", active = c.settings.torch, enabled = c.caps.hasFlash,
                ) { c.update { it.copy(torch = !it.torch) } }
                QualityPicker(c)
                RoundIcon(Icons.Rounded.Tune, "Camera settings", big = true) { showSettings = true }
            }
        }

        // Dim / battery-saver overlay
        AnimatedVisibility(dimmed, enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier.fillMaxSize().background(Color.Black)
                    .clickable(remember { MutableInteractionSource() }, null) { onDim(false) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (c.connected) "● Streaming to PC" else "Waiting for PC…",
                        color = if (c.connected) Live.copy(alpha = .6f) else Color.Gray)
                    Text("Tap to wake", color = Color.DarkGray, fontSize = 12.sp)
                }
            }
        }
    }

    if (showWifi) {
        ModalBottomSheet(
            onDismissRequest = { showWifi = false },
            containerColor = MaterialTheme.colorScheme.surface,
        ) { WifiSheet(c) }
    }

    if (showSettings) {
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            containerColor = MaterialTheme.colorScheme.surface,
            scrimColor = Color.Transparent,
        ) { SettingsSheet(c) }
    }
}

// ====================================================================== pieces
@Composable
fun StatusPill(c: CameraController) {
    val color = if (c.connected && c.problem == null) Live else Waiting
    Row(
        Modifier.clip(CircleShape).background(Glass).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                c.problem != null -> c.problem!!
                c.connected -> "Live via ${linkName(c.link)}  ·  ${c.frameSize}  ·  ${c.fps.roundToInt()} fps"
                c.wifiMode && c.tetherActive -> "USB tethering on  ·  code ${c.pairCode.chunked(3).joinToString(" ")}"
                c.wifiMode -> "Wi-Fi code ${c.pairCode.chunked(3).joinToString(" ")}  ·  or plug in USB"
                else -> "Plug the USB cable into your PC"
            },
            color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
fun RoundIcon(
    icon: ImageVector, desc: String, active: Boolean = false, enabled: Boolean = true,
    big: Boolean = false, onClick: () -> Unit,
) {
    val size = if (big) 60.dp else 48.dp
    FilledIconButton(
        onClick = onClick, enabled = enabled, modifier = Modifier.size(size),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (active) Accent else Glass,
            contentColor = if (active) Color(0xFF0B1020) else Color.White,
            disabledContainerColor = Glass.copy(alpha = .4f),
            disabledContentColor = Color.Gray,
        ),
    ) { Icon(icon, desc, Modifier.size(if (big) 28.dp else 22.dp)) }
}

@Composable
fun LensSelector(c: CameraController) {
    if (c.lenses.isEmpty()) return
    Row(
        Modifier.clip(CircleShape).background(Glass).padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        c.lenses.forEachIndexed { i, lens ->
            val selected = i == c.lensIndex
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(if (selected) Color.White else Color.Transparent)
                    .clickable { c.selectLens(i) },
                contentAlignment = Alignment.Center,
            ) {
                if (lens.front) Icon(Icons.Rounded.Cameraswitch, "Front camera",
                    tint = if (selected) Color.Black else Color.White, modifier = Modifier.size(20.dp))
                else Text(lens.short, color = if (selected) Color.Black else Color.White,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun QualityPicker(c: CameraController) {
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { open = true }, shape = CircleShape, color = Glass,
            border = BorderStroke(1.dp, Color.White.copy(alpha = .15f)),
        ) {
            Row(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.HighQuality, null, tint = Accent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("${RESOLUTIONS[c.resIndex].short} · ${c.settings.fps}fps", color = Color.White,
                    fontWeight = FontWeight.SemiBold)
            }
        }
        DropdownMenu(open, { open = false }) {
            RESOLUTIONS.forEachIndexed { i, r ->
                DropdownMenuItem(
                    text = { Text(r.label) },
                    onClick = { c.selectResolution(i); open = false },
                    trailingIcon = { if (i == c.resIndex) Icon(Icons.Rounded.Check, null) },
                )
            }
        }
    }
}

@Composable
fun QuickBrightness(c: CameraController) {
    val caps = c.caps
    Row(
        Modifier.padding(horizontal = 32.dp).clip(CircleShape).background(Glass)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.WbSunny, "Brightness", tint = Color.White, modifier = Modifier.size(18.dp))
        Slider(
            value = c.settings.ev.toFloat(),
            onValueChange = { v -> c.update { it.copy(ev = v.roundToInt()) } },
            valueRange = caps.evMin.toFloat()..caps.evMax.toFloat(),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        Text(evText(c.settings.ev, caps.evStep), color = Color.White, fontSize = 12.sp,
            modifier = Modifier.width(64.dp), maxLines = 1)
    }
}

// ====================================================================== Wi-Fi sheet
@Composable
fun WifiSheet(c: CameraController) {
    val recentWrong = System.currentTimeMillis() - c.wrongCodeAt < 15_000
    Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Wi-Fi & cable without debugging", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        SwitchRow("Allow connection with a code", "Over Wi-Fi, or over the USB cable with USB tethering", c.wifiMode) { c.enableWifi(it) }
        if (c.wifiMode) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Type this code in PhoneCam on the PC", color = MaterialTheme.colorScheme.secondary, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(c.pairCode.chunked(3).joinToString("  "), fontSize = 44.sp, fontWeight = FontWeight.Bold,
                        color = Accent, letterSpacing = 4.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(c.wifiAddress?.let { "Phone address: $it" + if (c.tetherActive) "  (USB cable)" else "" }
                        ?: "Not on Wi-Fi - connect the phone to Wi-Fi or turn on USB tethering",
                        color = if (c.wifiAddress == null) Waiting else MaterialTheme.colorScheme.secondary, fontSize = 13.sp)
                }
            }
            if (recentWrong) Text("A PC just tried a wrong code.", color = Waiting, fontSize = 13.sp)
            if (c.connected) Text("● Connected via ${linkName(c.link)}" +
                if (c.link == "wifi" && c.wifiSmooth) "  ·  picture quality ${c.liveJpeg}%" else "",
                color = Live, fontWeight = FontWeight.Medium)

            // Cable without USB debugging
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (c.tetherActive) "✓ USB tethering is on" else "Use the cable without USB debugging",
                        fontWeight = FontWeight.SemiBold, color = if (c.tetherActive) Live else Color.White)
                    Hint(if (c.tetherActive) "The PC can now connect through the cable: fast and smooth, no debugging needed."
                         else "Plug the phone into the PC, then turn on Settings > Network > Hotspot & tethering > " +
                              "USB tethering. The PC then connects through the cable with this code: as smooth as USB, " +
                              "no Developer options. (Tip: turn off mobile data so the PC doesn't use it for internet.)")
                }
            }
            SwitchRow("Smoother on Wi-Fi", "720p and automatic picture quality over Wi-Fi (cable always gets full quality)",
                c.wifiSmooth) { c.changeWifiSmooth(it) }
            TextButton(onClick = { c.regenerateCode() }) {
                Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("New code")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

fun linkName(link: String) = when (link) { "tether" -> "USB cable (tethering)"; "wifi" -> "Wi-Fi"; else -> "USB" }

// ====================================================================== settings sheet
@Composable
fun SettingsSheet(c: CameraController) {
    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf(
        "Light" to Icons.Rounded.WbSunny,
        "Focus" to Icons.Rounded.CenterFocusStrong,
        "Color" to Icons.Rounded.Palette,
        "Video" to Icons.Rounded.Videocam,
    )
    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Camera settings", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("PhoneCam ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { c.reset() }) {
                Icon(Icons.Rounded.RestartAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Reset")
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEachIndexed { i, (name, icon) ->
                val sel = i == tab
                Surface(
                    onClick = { tab = i }, shape = RoundedCornerShape(14.dp),
                    color = if (sel) Accent.copy(alpha = .18f) else MaterialTheme.colorScheme.surfaceContainer,
                    border = if (sel) BorderStroke(1.dp, Accent) else null,
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icon, null, tint = if (sel) Accent else Color.White, modifier = Modifier.size(20.dp))
                        Text(name, fontSize = 12.sp, color = if (sel) Accent else Color.White)
                    }
                }
            }
        }
        Column(
            Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (tab) {
                0 -> LightTab(c)
                1 -> FocusTab(c)
                2 -> ColorTab(c)
                else -> VideoTab(c)
            }
        }
    }
}

@Composable
fun LightTab(c: CameraController) {
    val s = c.settings; val caps = c.caps
    Choice("Exposure", listOf("auto" to "Auto", "manual" to "Manual (Pro)"),
        if (s.manualExposure) "manual" else "auto",
        disabled = if (caps.manualSensor) emptySet() else setOf("manual"),
    ) { v -> c.update { it.copy(manualExposure = v == "manual") } }
    if (!caps.manualSensor) Hint("This lens doesn't allow manual ISO/shutter.")

    if (!s.manualExposure) {
        if (caps.evSupported) SliderRow("Brightness", evText(s.ev, caps.evStep),
            s.ev.toFloat(), caps.evMin.toFloat()..caps.evMax.toFloat()) { v -> c.update { it.copy(ev = v.roundToInt()) } }
        if (caps.aeLock) SwitchRow("Lock exposure", "Keep brightness fixed when the scene changes", s.aeLock) { v ->
            c.update { it.copy(aeLock = v) } }
    } else {
        SliderRow("ISO", "${s.iso}", logPos(s.iso.toDouble(), caps.isoMin.toDouble(), caps.isoMax.toDouble()), 0f..1f) { t ->
            c.update { it.copy(iso = logVal(t, caps.isoMin.toDouble(), caps.isoMax.toDouble()).roundToInt()) } }
        SliderRow("Shutter speed", shutterText(s.exposureNs),
            logPos(s.exposureNs.toDouble(), caps.expMinNs.toDouble(), caps.expMaxNs.toDouble()), 0f..1f) { t ->
            c.update { it.copy(exposureNs = logVal(t, caps.expMinNs.toDouble(), caps.expMaxNs.toDouble()).roundToLong()) } }
        Hint("Slower than 1/${s.fps} lowers the frame rate.")
    }
    if (caps.antibanding.size > 1) Choice("Anti-flicker (indoor lights)",
        caps.antibanding.map { it to abLabel(it) }, s.antibanding) { v -> c.update { it.copy(antibanding = v) } }
    if (caps.hasFlash) SwitchRow("Flashlight", "Use the phone's LED as a light", s.torch) { v ->
        c.update { it.copy(torch = v) } }
}

@Composable
fun FocusTab(c: CameraController) {
    val s = c.settings; val caps = c.caps
    if (caps.minFocusDist == 0f) { Hint("This lens has fixed focus."); return }
    Choice("Focus mode", listOf("auto" to "Auto", "manual" to "Manual"),
        if (s.manualFocus) "manual" else "auto",
        disabled = if (caps.manualFocus) emptySet() else setOf("manual"),
    ) { v -> c.update { it.copy(manualFocus = v == "manual") } }
    if (s.manualFocus) {
        SliderRow("Focus distance", focusText(s.focus, caps.minFocusDist), s.focus, 0f..1f) { v ->
            c.update { it.copy(focus = v) } }
        Row(Modifier.fillMaxWidth()) {
            Text("Far", color = MaterialTheme.colorScheme.secondary, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text("Near (macro)", color = MaterialTheme.colorScheme.secondary, fontSize = 12.sp)
        }
    } else {
        Hint("Tap anywhere on the preview (here or in the PC app) to focus on that spot.")
    }
}

@Composable
fun ColorTab(c: CameraController) {
    val s = c.settings; val caps = c.caps
    Choice("White balance", caps.awb.map { it to awbLabel(it) }, s.awb) { v -> c.update { it.copy(awb = v) } }
    if (caps.awbLock) SwitchRow("Lock white balance", "Stop colors shifting", s.awbLock) { v ->
        c.update { it.copy(awbLock = v) } }
}

@Composable
fun VideoTab(c: CameraController) {
    val s = c.settings; val caps = c.caps
    Choice("Quality", RESOLUTIONS.mapIndexed { i, r -> "$i" to r.short }, "${c.resIndex}") { v ->
        c.selectResolution(v.toInt()) }
    if (caps.fps.size > 1) Choice("Frame rate", caps.fps.map { "$it" to "$it fps" }, "${s.fps}") { v ->
        c.update { it.copy(fps = v.toInt()) } }
    SliderRow("Image quality", "${s.jpeg}%", s.jpeg.toFloat(), 50f..98f) { v -> c.update { it.copy(jpeg = v.roundToInt()) } }
    Hint("Higher looks sharper but uses more of the USB link.")
    if (caps.stabilization || caps.ois) SwitchRow("Stabilization", "Reduce shake (handheld)", s.stabilization) { v ->
        c.update { it.copy(stabilization = v) } }
    if (caps.noise.size > 1) Choice("Noise reduction", caps.noise.map { it to modeLabel(it) }, s.noise) { v ->
        c.update { it.copy(noise = v) } }
    if (caps.edge.size > 1) Choice("Detail enhancement", caps.edge.map { it to modeLabel(it) }, s.edge) { v ->
        c.update { it.copy(edge = v) } }
    if (caps.zoomMax > caps.zoomMin) SliderRow("Zoom", "%.1f×".format(s.zoom), s.zoom, caps.zoomMin..caps.zoomMax) { v ->
        c.update { it.copy(zoom = v) } }
    if (c.delayText.isNotEmpty()) Hint("Delay now: ${c.delayText}")
}

// ====================================================================== setting widgets
@Composable
fun SliderRow(title: String, value: String, v: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0,
              onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(title, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Text(value, color = Accent, fontWeight = FontWeight.SemiBold)
        }
        Slider(value = v.coerceIn(range), onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            subtitle?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary) }
        }
        Switch(checked, onChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Choice(title: String, options: List<Pair<String, String>>, selected: String,
           disabled: Set<String> = emptySet(), onSelect: (String) -> Unit) {
    Column {
        Text(title, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { (key, label) ->
                FilterChip(
                    selected = key == selected, onClick = { onSelect(key) }, label = { Text(label) },
                    enabled = key !in disabled,
                    leadingIcon = if (key == selected) {{ Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }} else null,
                )
            }
        }
    }
}

@Composable
fun Hint(text: String) = Text(text, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)

// ====================================================================== formatting
fun evText(ev: Int, step: Float): String {
    val v = ev * step
    return if (ev == 0) "0 EV" else "%+.1f EV".format(v)
}

fun shutterText(ns: Long): String {
    val s = ns / 1e9
    return if (s >= 0.3) "%.1fs".format(s) else "1/${(1 / s).roundToInt()}"
}

fun focusText(f: Float, minFocus: Float): String {
    val d = f * minFocus
    return if (d <= 0.01f) "∞" else if (1 / d >= 1) "%.1f m".format(1 / d) else "${(100 / d).roundToInt()} cm"
}

fun logPos(v: Double, min: Double, max: Double): Float =
    if (max <= min) 0f else (ln(v / min) / ln(max / min)).toFloat().coerceIn(0f, 1f)

fun logVal(t: Float, min: Double, max: Double): Double = min * (max / min).pow(t.toDouble())

fun awbLabel(k: String) = when (k) {
    "auto" -> "Auto"; "daylight" -> "Daylight"; "cloudy" -> "Cloudy"; "shade" -> "Shade"
    "incandescent" -> "Warm bulb"; "fluorescent" -> "Fluorescent"; "warm-fluorescent" -> "Warm fluorescent"
    "twilight" -> "Twilight"; else -> k
}

fun abLabel(k: String) = when (k) { "auto" -> "Auto"; "50hz" -> "50 Hz"; "60hz" -> "60 Hz"; else -> "Off" }
fun modeLabel(k: String) = when (k) { "off" -> "Off"; "fast" -> "Normal"; "hq" -> "High"; else -> k }
