package com.phonecam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {

    companion object {
        const val PORT = 4747
    }

    private data class Lens(val info: CameraInfo, val label: String, val front: Boolean)
    private data class Res(val label: String, val size: Size)

    private val resolutions = listOf(
        Res("Full HD 1080p (recommended)", Size(1920, 1080)),
        Res("HD 720p (smoothest)", Size(1280, 720)),
        Res("1440p", Size(2560, 1440)),
        Res("4K 2160p (best detail)", Size(3840, 2160)),
    )

    private lateinit var previewView: PreviewView
    private lateinit var status: TextView
    private lateinit var lensSpinner: Spinner
    private lateinit var resSpinner: Spinner
    private lateinit var panel: View

    private val server = StreamServer(PORT)
    private val encoder = JpegEncoder()
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var preview: Preview? = null
    private var lenses: List<Lens> = emptyList()
    private var lensIndex = 0
    private var resIndex = 0
    @Volatile private var jpegQuality = 88
    @Volatile private var currentFront = false
    @Volatile private var frameSize = ""
    private var torchOn = false

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else status.text = "Camera permission is needed. Enable it in Settings > Apps > PhoneCam."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview)
        status = findViewById(R.id.status)
        lensSpinner = findViewById(R.id.lens)
        resSpinner = findViewById(R.id.resolution)
        panel = findViewById(R.id.panel)

        resSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            resolutions.map { it.label })
        resSpinner.onItemSelectedListener = onSelect { i ->
            if (i != resIndex) { resIndex = i; bindCamera() }
        }
        lensSpinner.onItemSelectedListener = onSelect { i ->
            if (i != lensIndex) { lensIndex = i; bindCamera() }
        }

        findViewById<SeekBar>(R.id.jpeg).setOnSeekBarChangeListener(onSeek { jpegQuality = it })
        findViewById<SeekBar>(R.id.zoom).setOnSeekBarChangeListener(onSeek {
            camera?.cameraControl?.setLinearZoom(it / 100f)
        })
        findViewById<Button>(R.id.torch).setOnClickListener {
            val cam = camera ?: return@setOnClickListener
            if (!cam.cameraInfo.hasFlashUnit()) {
                Toast.makeText(this, "This lens has no flashlight", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            torchOn = !torchOn
            cam.cameraControl.enableTorch(torchOn)
        }
        findViewById<Button>(R.id.hide).setOnClickListener { panel.visibility = View.GONE }
        status.setOnClickListener { panel.visibility = View.VISIBLE }

        setupTapToFocus()

        server.onClientChanged = { runOnUiThread { updateStatus() } }
        server.start()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermission.launch(Manifest.permission.CAMERA)

        tickStatus()
    }

    // ------------------------------------------------------------ camera setup
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            lenses = listLenses(provider!!)
            if (lenses.isEmpty()) { status.text = "No camera found"; return@addListener }
            lensSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                lenses.map { it.label })
            lensIndex = lenses.indexOfFirst { !it.front }.coerceAtLeast(0) // main back camera
            lensSpinner.setSelection(lensIndex)
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun listLenses(p: ProcessCameraProvider): List<Lens> {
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
            val mp = pixels?.let { (it.width.toLong() * it.height / 1_000_000.0) }
            Triple(info, front, Pair(eq, mp))
        }
        val backs = raw.filter { !it.second }
        // The "main" lens: the back lens whose focal length is closest to a typical 24-28mm.
        val main = backs.minByOrNull { abs((it.third.first ?: 26) - 26) }
        val ordered = listOfNotNull(main) + backs.filter { it != main } + raw.filter { it.second }
        return ordered.map { (info, front, spec) ->
            val (eq, mp) = spec
            val kind = when {
                front -> "Front"
                info == main?.first -> "Main"
                eq != null && eq < 20 -> "Ultra-wide"
                eq != null && eq > 40 -> "Telephoto"
                else -> "Back"
            }
            val details = listOfNotNull(
                eq?.let { "${it}mm" },
                mp?.let { "%.0f MP".format(it) },
            ).joinToString(" · ")
            Lens(info, if (details.isEmpty()) kind else "$kind ($details)", front)
        }
    }

    private fun bindCamera() {
        val p = provider ?: return
        val lens = lenses.getOrNull(lensIndex) ?: return
        val res = resolutions[resIndex].size
        currentFront = lens.front
        torchOn = false

        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(res,
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            .build()

        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0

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
                    try {
                        if (server.clientConnected) {
                            frameSize = "${image.width}x${image.height}"
                            val jpeg = encoder.encode(image, jpegQuality)
                            server.publish(StreamServer.Frame(jpeg, image.imageInfo.rotationDegrees, currentFront))
                        }
                    } finally {
                        image.close()
                    }
                }
            }

        try {
            p.unbindAll()
            camera = p.bindToLifecycle(this, lens.info.cameraSelector, preview, analysis)
        } catch (e: Exception) {
            // Some phones can't run preview + high-res analysis together: drop the preview.
            try {
                p.unbindAll()
                camera = p.bindToLifecycle(this, lens.info.cameraSelector, analysis)
                Toast.makeText(this, "Preview off to allow this quality", Toast.LENGTH_LONG).show()
            } catch (e2: Exception) {
                status.text = "Camera error: ${e2.message}"
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val rotation = previewView.display?.rotation ?: return
        analysis?.targetRotation = rotation
        preview?.targetRotation = rotation
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        previewView.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val point = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
            }
            true
        }
    }

    // ------------------------------------------------------------ status
    private var lastFrames = 0L
    private fun tickStatus() {
        status.postDelayed({
            updateStatus()
            tickStatus()
        }, 1000)
    }

    private fun updateStatus() {
        val frames = server.sentFrames
        val fps = frames - lastFrames
        lastFrames = frames
        status.text = if (server.clientConnected)
            "● Streaming to PC  $frameSize  $fps fps   (tap to show controls)"
        else
            "Waiting for PC… plug in the USB cable and open PhoneCam on the PC"
    }

    override fun onDestroy() {
        super.onDestroy()
        server.stop()
        analysisExecutor.shutdown()
    }

    // ------------------------------------------------------------ small helpers
    private fun onSelect(f: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = f(pos)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun onSeek(f: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) { if (fromUser) f(value) }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }
}
