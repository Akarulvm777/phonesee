package com.phonecam.app

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class Lens(val info: CameraInfo?, val label: String, val short: String, val front: Boolean)
data class Res(val label: String, val short: String, val size: Size)

val RESOLUTIONS = listOf(
    Res("HD 720p", "720p", Size(1280, 720)),
    Res("Full HD 1080p", "1080p", Size(1920, 1080)),
    Res("QHD 1440p", "1440p", Size(2560, 1440)),
    Res("4K UHD", "4K", Size(3840, 2160)),
)

/** Owns the camera, applies every setting, and talks to the PC. All public calls on the main thread. */
class CameraController(
    private val context: Context,
    private val owner: LifecycleOwner,
    val previewView: PreviewView,
) {
    companion object { const val PORT = 4747 }

    // ---- observable UI state
    var settings by mutableStateOf(CamSettings())
        private set
    var caps by mutableStateOf(Caps())
        private set
    var lenses by mutableStateOf(listOf<Lens>())
        private set
    var lensIndex by mutableIntStateOf(0)
        private set
    var resIndex by mutableIntStateOf(1)
        private set
    var connected by mutableStateOf(false)
        private set
    var fps by mutableFloatStateOf(0f)
        private set
    var frameSize by mutableStateOf("")
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var focusPoint by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    /** Set when the PC is connected but the camera isn't giving us frames. */
    var problem by mutableStateOf<String?>(null)
        private set

    /** Delay meter (ms, smoothed): camera capture -> frame ready, and JPEG encoding time. */
    @Volatile var cameraMs = 0.0
        private set
    @Volatile var encodeMs = 0.0
        private set
    @Volatile private var realtimeTimestamps = false
    @Volatile private var framesSeen = 0L
    @Volatile private var framesEncoded = 0L
    @Volatile private var encodeErrors = 0L
    @Volatile private var lastError: String? = null
    private var lastSeen = 0L
    private var noFrameSeconds = 0
    private var rebindTries = 0

    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("phonecam", Context.MODE_PRIVATE)
    private val server = StreamServer(PORT)
    private val encoder = JpegEncoder()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var preview: Preview? = null
    @Volatile private var jpegQuality = 88
    @Volatile private var currentFront = false
    @Volatile private var lastFrameSize = ""
    private var lastFrames = 0L

    // ---- Wi-Fi connection (alternative to the USB cable)
    var wifiMode by mutableStateOf(false)
        private set
    var pairCode by mutableStateOf("")
        private set
    var wifiAddress by mutableStateOf<String?>(null)
        private set
    var viaWifi by mutableStateOf(false)
        private set
    /** "usb" (adb), "tether" (USB tethering) or "wifi" for the connected PC. */
    var link by mutableStateOf("usb")
        private set
    /** On plain Wi-Fi: stream 720p and adapt picture quality to the link (smoother). */
    var wifiSmooth by mutableStateOf(true)
        private set
    /** Picture quality actually used right now (auto-lowered on a slow Wi-Fi). */
    var liveJpeg by mutableIntStateOf(88)
        private set
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    /** USB tethering is on (cable network to the PC, no USB debugging needed). */
    var tetherActive by mutableStateOf(false)
        private set
    var wrongCodeAt by mutableStateOf(0L)
        private set
    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    private var ticks = 0

    init {
        prefs.getString("settings", null)?.let {
            try { settings = CamSettings().merge(JSONObject(it)).copy(torch = false, zoom = 1f) } catch (_: Exception) {}
        }
        resIndex = prefs.getInt("res", 1).coerceIn(0, RESOLUTIONS.lastIndex)
        pairCode = prefs.getString("pairCode", null) ?: newPairCode()
        server.pairCode = pairCode
        server.deviceName = android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + android.os.Build.MODEL
        wifiSmooth = prefs.getBoolean("wifiSmooth", true)
        server.onClientChanged = { c -> main.post { onClient(c) } }
        server.onCommand = { cmd -> main.post { handleCommand(cmd) } }
        server.onWrongCode = { main.post { wrongCodeAt = System.currentTimeMillis() } }
        server.start()
        if (prefs.getBoolean("wifi", false)) enableWifi(true)
        tick()
    }

    // ------------------------------------------------------------------ Wi-Fi
    private fun newPairCode(): String {
        val code = (java.security.SecureRandom().nextInt(900_000) + 100_000).toString()
        prefs.edit().putString("pairCode", code).apply()
        return code
    }

    fun enableWifi(on: Boolean) {
        wifiMode = on
        prefs.edit().putBoolean("wifi", on).apply()
        server.setWifi(on)
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        if (on) {
            // without this many phones ignore the PC's "where are you?" broadcast
            if (multicastLock == null) multicastLock = wm.createMulticastLock("phonecam").apply { setReferenceCounted(false) }
            multicastLock?.acquire()
        } else {
            multicastLock?.release()
        }
        wifiAddress = localWifiAddress()
    }

    /** New code: PCs that knew the old one can no longer connect. */
    fun regenerateCode() {
        pairCode = newPairCode()
        server.pairCode = pairCode
    }

    /** Address to show under the code: the USB tethering one first (faster), else Wi-Fi. */
    private fun localWifiAddress(): String? {
        val addrs = server.localAddresses()
        tetherActive = addrs.any { it.second == "tether" }
        return addrs.firstOrNull()?.first
    }

    // ------------------------------------------------------------------ lifecycle
    fun start() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            provider = future.get()
            lenses = listLenses(provider!!)
            if (lenses.isEmpty()) { error = "No camera found"; return@addListener }
            val saved = prefs.getString("lens", null)
            lensIndex = lenses.indexOfFirst { it.label == saved }.takeIf { it >= 0 }
                ?: lenses.indexOfFirst { it.label.startsWith("Main") }.takeIf { it >= 0 }
                ?: lenses.indexOfFirst { !it.front }.coerceAtLeast(0)
            bind()
        }, ContextCompat.getMainExecutor(context))
    }

    /** Fake state for UI screenshot tests (no camera). */
    internal fun debugFill() {
        caps = Caps(evSupported = true, evMin = -12, evMax = 12, evStep = 1f / 6, manualSensor = true,
            isoMin = 50, isoMax = 3200, aeLock = true, antibanding = listOf("auto", "50hz", "60hz", "off"),
            manualFocus = true, minFocusDist = 10f, awb = Caps.AWB.keys.toList().take(6), awbLock = true,
            fps = listOf(15, 24, 30, 60), stabilization = true, noise = listOf("off", "fast", "hq"),
            edge = listOf("off", "fast", "hq"), zoomMin = 0.6f, zoomMax = 10f, hasFlash = true)
        settings = settings.copy(ev = 4)
        connected = true; fps = 30f; frameSize = "1920×1080"
        lenses = listOf(Lens(null, "Ultra-wide", "0.6×", false), Lens(null, "Main", "1×", false),
            Lens(null, "Telephoto", "3×", false), Lens(null, "Front", "Front", true))
        lensIndex = 1
    }

    internal fun debugWifi() {
        wifiMode = true; pairCode = "482913"; wifiAddress = "192.168.1.42"; connected = false
    }

    fun release() {
        multicastLock?.release()
        wifiLock?.release()
        server.stop()
        analysisExecutor.shutdown()
    }

    private fun tick() {
        main.postDelayed({
            val n = server.sentFrames
            fps = (n - lastFrames).toFloat()
            lastFrames = n
            frameSize = lastFrameSize
            ticks++
            if (ticks % 3 == 0 || (wifiMode && wifiAddress == null)) wifiAddress = localWifiAddress()
            checkHealth()
            tick()
        }, 1000)
    }

    /** Every second: notice a stalled camera, retry it, and tell the PC how things are going. */
    private fun onClient(c: Boolean) {
        connected = c
        viaWifi = c && server.clientIsWifi
        val newLink = if (c) server.clientLink else "usb"
        val resChanges = effectiveRes(newLink) != effectiveRes(link)
        link = newLink
        liveJpeg = settings.jpeg
        jpegQuality = settings.jpeg
        // Keep the phone's Wi-Fi radio at full speed while streaming over Wi-Fi (no power-save stutter).
        if (c && link == "wifi") {
            if (wifiLock == null) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val mode = if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                           else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "phonecam").apply { setReferenceCounted(false) }
            }
            wifiLock?.acquire()
        } else {
            wifiLock?.release()
        }
        if (resChanges) bind()
        if (c) broadcastState()
    }

    /** 720p over plain Wi-Fi when "smooth" is on; full chosen quality on cable (adb or tethering). */
    private fun effectiveRes(forLink: String = link): Int =
        if (forLink == "wifi" && wifiSmooth && resIndex > 0) 0 else resIndex

    fun changeWifiSmooth(on: Boolean) {
        wifiSmooth = on
        prefs.edit().putBoolean("wifiSmooth", on).apply()
        liveJpeg = settings.jpeg; jpegQuality = settings.jpeg
        if (connected && link == "wifi") bind()
    }

    /** Every second on Wi-Fi: lower picture quality when the link can't keep up, raise it when it can. */
    private fun adaptQuality() {
        if (!connected || link == "usb" || !wifiSmooth) return
        val ack = server.ackMs
        val target = settings.fps
        val q = liveJpeg
        liveJpeg = when {
            ack > 150 || fps < target * 0.6f -> maxOf(40, q - 10)
            ack > 90 || fps < target * 0.8f -> maxOf(40, q - 4)
            ack < 50 && fps >= target * 0.9f -> minOf(settings.jpeg, q + 2)
            else -> q
        }
        jpegQuality = liveJpeg
    }

    private fun checkHealth() {
        adaptQuality()
        delayText = if (connected && framesEncoded > 0)
            "camera ${cameraMs.toInt()} ms · encode ${encodeMs.toInt()} ms · ${if (link == "wifi") "Wi-Fi" else "cable"}+PC ${server.ackMs.toInt()} ms"
        else ""
        val seen = framesSeen
        noFrameSeconds = if (seen == lastSeen && camera != null) noFrameSeconds + 1 else 0
        lastSeen = seen
        problem = when {
            lastError != null && encodeErrors > 0 && framesEncoded == 0L -> "Can't encode frames: $lastError"
            noFrameSeconds >= 3 -> "Camera isn't sending frames"
            else -> null
        }
        if (noFrameSeconds == 4 && rebindTries < 3) {   // stalled: restart the camera once in a while
            rebindTries++
            bind()
        }
        if (seen > 0 && noFrameSeconds == 0) rebindTries = 0
        if (server.clientConnected) server.sendStatus(JSONObject()
            .put("seen", seen).put("encoded", framesEncoded).put("errors", encodeErrors)
            .put("lastError", lastError ?: "").put("problem", problem ?: "")
            .put("size", lastFrameSize)
            .put("camMs", cameraMs.toInt()).put("encMs", encodeMs.toInt()).put("ackMs", server.ackMs.toInt())
            .put("jpeg", jpegQuality).put("link", link))
    }

    // ------------------------------------------------------------------ user actions
    fun update(change: (CamSettings) -> CamSettings) {
        val old = settings
        settings = sanitize(change(old))
        apply()
        save()
        broadcastStateSoon()
    }

    fun selectLens(i: Int) {
        if (i == lensIndex || i !in lenses.indices) return
        lensIndex = i
        settings = settings.copy(zoom = 1f, torch = false, manualFocus = false)
        save()
        bind()
    }

    fun selectResolution(i: Int) {
        if (i == resIndex || i !in RESOLUTIONS.indices) return
        resIndex = i
        save()
        bind()
    }

    fun reset() {
        settings = CamSettings(fps = settings.fps.takeIf { it in caps.fps } ?: 30)
        apply(); save(); broadcastStateSoon()
    }

    /** Tap on the phone preview. */
    @SuppressLint("ClickableViewAccessibility")
    fun installTapToFocus() {
        previewView.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val point = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                focusAt(point)
                focusPoint = ev.x / v.width to ev.y / v.height
                v.performClick()
            }
            true
        }
    }

    /** Tap from the PC, in normalized coordinates of the raw (unrotated) camera frame. */
    private fun focusAtFrame(u: Float, v: Float) {
        val a = analysis ?: return
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f, a).createPoint(u, v)
        focusAt(point)
    }

    private fun focusAt(point: androidx.camera.core.MeteringPoint) {
        if (settings.manualFocus) update { it.copy(manualFocus = false) }
        val action = FocusMeteringAction.Builder(point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB)
            .setAutoCancelDuration(5, TimeUnit.SECONDS)
            .build()
        camera?.cameraControl?.startFocusAndMetering(action)
        main.removeCallbacks(clearFocusPoint)
        main.postDelayed(clearFocusPoint, 1500)
    }

    private val clearFocusPoint = Runnable { focusPoint = null }

    // ------------------------------------------------------------------ PC commands
    private fun handleCommand(cmd: JSONObject) {
        cmd.optJSONObject("set")?.let { o -> update { it.merge(o) } }
        if (cmd.has("lens")) selectLens(cmd.getInt("lens"))
        if (cmd.has("resolution")) selectResolution(cmd.getInt("resolution"))
        cmd.optJSONArray("tap")?.let { focusAtFrame(it.getDouble(0).toFloat(), it.getDouble(1).toFloat()) }
        if (cmd.optBoolean("reset")) reset()
        if (cmd.optBoolean("state")) broadcastState()
    }

    private val broadcastRunnable = Runnable { broadcastState() }
    private fun broadcastStateSoon() {
        main.removeCallbacks(broadcastRunnable)
        main.postDelayed(broadcastRunnable, 120)
    }

    private fun broadcastState() {
        if (!server.clientConnected) return
        server.sendState(JSONObject()
            .put("caps", caps.toJson())
            .put("settings", settings.toJson())
            .put("lenses", JSONArray(lenses.map { it.label }))
            .put("lens", lensIndex)
            .put("resolutions", JSONArray(RESOLUTIONS.map { it.short }))
            .put("resolution", resIndex)
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("link", server.clientLink))
    }

    private fun save() {
        prefs.edit()
            .putString("settings", settings.toJson().toString())
            .putInt("res", resIndex)
            .putString("lens", lenses.getOrNull(lensIndex)?.label)
            .apply()
    }

    // ------------------------------------------------------------------ camera
    private fun sanitize(s: CamSettings): CamSettings {
        val c = caps
        return s.copy(
            ev = s.ev.coerceIn(c.evMin, c.evMax),
            iso = s.iso.coerceIn(c.isoMin, c.isoMax),
            exposureNs = s.exposureNs.coerceIn(c.expMinNs, c.expMaxNs),
            focus = s.focus.coerceIn(0f, 1f),
            jpeg = s.jpeg.coerceIn(40, 98),
            zoom = s.zoom.coerceIn(c.zoomMin, c.zoomMax),
            manualExposure = s.manualExposure && c.manualSensor,
            manualFocus = s.manualFocus && c.manualFocus,
            torch = s.torch && c.hasFlash,
        )
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun listLenses(p: ProcessCameraProvider): List<Lens> {
        class Raw(val info: CameraInfo, val front: Boolean, val eq: Int?, val mp: Double?)
        val raw = p.availableCameraInfos.map { info ->
            val c2 = Camera2CameraInfo.from(info)
            val front = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
            val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val pixels = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val eq = if (focal != null && sensor != null) {
                val diag = sqrt(sensor.width * sensor.width + sensor.height * sensor.height)
                (focal * 43.27f / diag).toInt()
            } else null
            Raw(info, front, eq, pixels?.let { it.width.toLong() * it.height / 1_000_000.0 })
        }
        val backs = raw.filter { !it.front }
        val main = backs.minByOrNull { abs((it.eq ?: 26) - 26) }
        val ordered = backs.sortedBy { it.eq ?: 26 } + raw.filter { it.front }
        return ordered.map { r ->
            val kind = when {
                r.front -> "Front"
                r === main -> "Main"
                r.eq != null && r.eq < 20 -> "Ultra-wide"
                r.eq != null && r.eq > 40 -> "Telephoto"
                else -> "Back"
            }
            val short = when {
                r.front -> "Front"
                r === main || r.eq == null || main?.eq == null -> "1×"
                else -> {
                    val z = r.eq.toFloat() / main.eq
                    if (z < 1f) "%.1f×".format(z) else if (abs(z - z.toInt()) < 0.15f) "${z.toInt()}×" else "%.1f×".format(z)
                }
            }
            val details = listOfNotNull(r.eq?.let { "${it}mm" }, r.mp?.let { "%.0f MP".format(it) }).joinToString(" · ")
            Lens(r.info, if (details.isEmpty()) kind else "$kind · $details", short, r.front)
        }
    }

    private fun bind() {
        val p = provider ?: return
        val lens = lenses.getOrNull(lensIndex) ?: return
        val info = lens.info ?: return
        currentFront = lens.front
        caps = Caps.query(info)
        realtimeTimestamps = usesRealtimeTimestamps(info)
        cameraMs = 0.0; encodeMs = 0.0
        settings = sanitize(settings.copy(fps = settings.fps.takeIf { it in caps.fps }
            ?: caps.fps.lastOrNull { it <= 30 } ?: caps.fps.first()))

        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(RESOLUTIONS[effectiveRes()].size,
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            // Only 1440p/4K may use slower high-resolution sensor modes; 720p/1080p stay at full frame rate.
            .setAllowedResolutionMode(if (effectiveRes() >= 2) ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
                else ResolutionSelector.PREFER_CAPTURE_RATE_OVER_HIGHER_RESOLUTION)
            .build()

        preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build())
            .setTargetRotation(rotation)
            .build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

        analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build().also { a ->
                a.setAnalyzer(analysisExecutor) { image ->
                    framesSeen++
                    try {
                        if (server.clientConnected && !server.busy) {
                            lastFrameSize = "${image.width}×${image.height}"
                            // how old is this camera picture already? (sensor timestamp vs. the same clock now)
                            val now = if (realtimeTimestamps) android.os.SystemClock.elapsedRealtimeNanos() else System.nanoTime()
                            val age = (now - image.imageInfo.timestamp) / 1e6
                            if (age in 0.0..5000.0) cameraMs = if (cameraMs == 0.0) age else cameraMs * 0.9 + age * 0.1
                            val t0 = System.nanoTime()
                            val jpeg = encoder.encode(image, jpegQuality)
                            val enc = (System.nanoTime() - t0) / 1e6
                            encodeMs = if (encodeMs == 0.0) enc else encodeMs * 0.9 + enc * 0.1
                            server.publish(StreamServer.Frame(jpeg, image.imageInfo.rotationDegrees, currentFront))
                            framesEncoded++
                        }
                    } catch (t: Throwable) {
                        // never let one bad frame kill the stream or the app
                        encodeErrors++
                        lastError = t.javaClass.simpleName + ": " + (t.message ?: "")
                    } finally {
                        image.close()
                    }
                }
            }

        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        try {
            p.unbindAll()
            camera = p.bindToLifecycle(owner, info.cameraSelector, preview, analysis)
            error = null
        } catch (e: Exception) {
            try {
                // Some phones can't run preview + high-res analysis together: drop the preview.
                p.unbindAll()
                camera = p.bindToLifecycle(owner, info.cameraSelector, analysis)
                error = "Preview off to allow this quality"
            } catch (e2: Exception) {
                error = "Camera error: ${e2.message}"
            }
        }
        camera?.cameraInfo?.cameraState?.observe(owner) { st ->
            val e = st.error
            error = when {
                e == null -> if (error?.startsWith("Camera problem") == true) null else error
                e.code == androidx.camera.core.CameraState.ERROR_CAMERA_IN_USE ||
                    e.code == androidx.camera.core.CameraState.ERROR_MAX_CAMERAS_IN_USE ->
                    "Camera problem: another app is using the camera"
                else -> "Camera problem (code ${e.code}), retrying…"
            }
        }
        noFrameSeconds = 0
        apply()
        broadcastStateSoon()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun usesRealtimeTimestamps(info: CameraInfo): Boolean = try {
        Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    } catch (_: Exception) { false }

    /** e.g. "camera 45 ms · encode 18 ms · cable/PC 30 ms" (updated every second while streaming) */
    var delayText by mutableStateOf("")
        private set

    fun onRotationChanged() {
        val rotation = previewView.display?.rotation ?: return
        analysis?.targetRotation = rotation
        preview?.targetRotation = rotation
    }

    /** Push every setting to the camera hardware. */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun apply() {
        val cam = camera ?: return
        val s = settings
        val c = caps
        val ctl = cam.cameraControl
        jpegQuality = if (connected && link != "usb" && wifiSmooth) minOf(liveJpeg, s.jpeg) else s.jpeg

        ctl.setZoomRatio(s.zoom)
        if (c.hasFlash) ctl.enableTorch(s.torch)
        if (c.evSupported && !s.manualExposure) ctl.setExposureCompensationIndex(s.ev)

        val b = CaptureRequestOptions.Builder()
        // Light
        if (s.manualExposure) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, s.iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, s.exposureNs)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION,
                max(s.exposureNs, 1_000_000_000L / s.fps))
        } else {
            if (c.aeLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, s.aeLock)
            // only ranges the camera really supports (an unsupported one can stop frames on some phones)
            Caps.fpsRange(c, s.fps)?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        Caps.ANTIBANDING[s.antibanding]?.takeIf { s.antibanding in c.antibanding }?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it)
        }
        // Focus
        if (s.manualFocus) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, s.focus * c.minFocusDist)
        }
        // Color
        if (s.awb != "auto") Caps.AWB[s.awb]?.takeIf { s.awb in c.awb }?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, it)
        }
        if (c.awbLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, s.awbLock)
        // Video quality
        if (c.stabilization) b.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (s.stabilization) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (c.ois) b.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (s.stabilization) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        Caps.NOISE[s.noise]?.takeIf { s.noise in c.noise }?.let {
            b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it)
        }
        Caps.EDGE[s.edge]?.takeIf { s.edge in c.edge }?.let {
            b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, it)
        }
        Camera2CameraControl.from(ctl).setCaptureRequestOptions(b.build())
    }
}
