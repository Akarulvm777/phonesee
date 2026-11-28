package com.phonecam.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import org.json.JSONArray
import org.json.JSONObject

/** Everything the user can change. Same keys are used by the PC app (JSON). */
data class CamSettings(
    // Light / exposure
    val ev: Int = 0,
    val manualExposure: Boolean = false,
    val iso: Int = 200,
    val exposureNs: Long = 16_666_666L,   // 1/60 s
    val aeLock: Boolean = false,
    val antibanding: String = "auto",     // auto | 50hz | 60hz | off
    val torch: Boolean = false,
    // Focus
    val manualFocus: Boolean = false,
    val focus: Float = 0f,                // 0 = far (infinity) .. 1 = closest
    // Color
    val awb: String = "auto",
    val awbLock: Boolean = false,
    // Video
    val fps: Int = 30,
    val stabilization: Boolean = false,
    val jpeg: Int = 88,
    val noise: String = "fast",           // off | fast | hq
    val edge: String = "fast",            // off | fast | hq  (detail enhancement)
    val zoom: Float = 1f,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ev", ev).put("manualExposure", manualExposure).put("iso", iso)
        .put("exposureNs", exposureNs).put("aeLock", aeLock).put("antibanding", antibanding)
        .put("torch", torch).put("manualFocus", manualFocus).put("focus", focus.toDouble())
        .put("awb", awb).put("awbLock", awbLock).put("fps", fps)
        .put("stabilization", stabilization).put("jpeg", jpeg).put("noise", noise)
        .put("edge", edge).put("zoom", zoom.toDouble())

    /** Returns a copy with any keys present in [o] applied (unknown keys ignored). */
    fun merge(o: JSONObject): CamSettings = copy(
        ev = o.optInt("ev", ev),
        manualExposure = o.optBoolean("manualExposure", manualExposure),
        iso = o.optInt("iso", iso),
        exposureNs = o.optLong("exposureNs", exposureNs),
        aeLock = o.optBoolean("aeLock", aeLock),
        antibanding = o.optString("antibanding", antibanding),
        torch = o.optBoolean("torch", torch),
        manualFocus = o.optBoolean("manualFocus", manualFocus),
        focus = o.optDouble("focus", focus.toDouble()).toFloat(),
        awb = o.optString("awb", awb),
        awbLock = o.optBoolean("awbLock", awbLock),
        fps = o.optInt("fps", fps),
        stabilization = o.optBoolean("stabilization", stabilization),
        jpeg = o.optInt("jpeg", jpeg),
        noise = o.optString("noise", noise),
        edge = o.optString("edge", edge),
        zoom = o.optDouble("zoom", zoom.toDouble()).toFloat(),
    )
}

/** What the selected lens supports. Controls for unsupported features are hidden. */
data class Caps(
    val evSupported: Boolean = false,
    val evMin: Int = 0,
    val evMax: Int = 0,
    val evStep: Float = 1f,
    val manualSensor: Boolean = false,
    val isoMin: Int = 100,
    val isoMax: Int = 1600,
    val expMinNs: Long = 100_000L,
    val expMaxNs: Long = 100_000_000L,
    val aeLock: Boolean = false,
    val antibanding: List<String> = emptyList(),
    val manualFocus: Boolean = false,
    val minFocusDist: Float = 0f,
    val awb: List<String> = listOf("auto"),
    val awbLock: Boolean = false,
    val fps: List<Int> = listOf(30),
    val fpsRanges: List<Pair<Int, Int>> = emptyList(),
    val stabilization: Boolean = false,
    val ois: Boolean = false,
    val noise: List<String> = emptyList(),
    val edge: List<String> = emptyList(),
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val hasFlash: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("evSupported", evSupported).put("evMin", evMin).put("evMax", evMax)
        .put("evStep", evStep.toDouble()).put("manualSensor", manualSensor)
        .put("isoMin", isoMin).put("isoMax", isoMax).put("expMinNs", expMinNs).put("expMaxNs", expMaxNs)
        .put("aeLock", aeLock).put("antibanding", JSONArray(antibanding))
        .put("manualFocus", manualFocus).put("minFocusDist", minFocusDist.toDouble())
        .put("awb", JSONArray(awb)).put("awbLock", awbLock).put("fps", JSONArray(fps))
        .put("stabilization", stabilization || ois).put("noise", JSONArray(noise))
        .put("edge", JSONArray(edge)).put("zoomMin", zoomMin.toDouble())
        .put("zoomMax", zoomMax.toDouble()).put("hasFlash", hasFlash)

    companion object {
        val AWB = linkedMapOf(
            "auto" to CameraMetadata.CONTROL_AWB_MODE_AUTO,
            "daylight" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            "cloudy" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            "shade" to CameraMetadata.CONTROL_AWB_MODE_SHADE,
            "incandescent" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
            "fluorescent" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
            "warm-fluorescent" to CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT,
            "twilight" to CameraMetadata.CONTROL_AWB_MODE_TWILIGHT,
        )
        val ANTIBANDING = linkedMapOf(
            "auto" to CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO,
            "50hz" to CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ,
            "60hz" to CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ,
            "off" to CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF,
        )
        val NOISE = linkedMapOf(
            "off" to CameraMetadata.NOISE_REDUCTION_MODE_OFF,
            "fast" to CameraMetadata.NOISE_REDUCTION_MODE_FAST,
            "hq" to CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
        )
        /** Best supported AE fps range for [fps]: fixed (fps,fps) if possible, otherwise (x,fps). */
        fun fpsRange(c: Caps, fps: Int): android.util.Range<Int>? =
            c.fpsRanges.filter { it.second == fps }.maxByOrNull { it.first }
                ?.let { android.util.Range(it.first, it.second) }

        val EDGE = linkedMapOf(
            "off" to CameraMetadata.EDGE_MODE_OFF,
            "fast" to CameraMetadata.EDGE_MODE_FAST,
            "hq" to CameraMetadata.EDGE_MODE_HIGH_QUALITY,
        )

        @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
        fun query(info: CameraInfo): Caps {
            val c = Camera2CameraInfo.from(info)
            val capabilities = c.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val manualSensor = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            val iso = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exp = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minFocus = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val afModes = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val awbModes = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
            val abModes = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
            val vstab = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
            val ois = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val nr = c.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
            val edge = c.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
            val fpsRanges = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val ex = info.exposureState
            val zoom = info.zoomState.value

            fun names(map: Map<String, Int>, avail: IntArray) = map.filter { avail.contains(it.value) }.keys.toList()

            return Caps(
                evSupported = ex.isExposureCompensationSupported,
                evMin = ex.exposureCompensationRange.lower,
                evMax = ex.exposureCompensationRange.upper,
                evStep = ex.exposureCompensationStep.toFloat(),
                manualSensor = manualSensor && iso != null && exp != null,
                isoMin = iso?.lower ?: 100,
                isoMax = iso?.upper ?: 1600,
                expMinNs = exp?.lower ?: 100_000L,
                // Keep the slowest shutter usable for live video (max 1/4 s).
                expMaxNs = minOf(exp?.upper ?: 100_000_000L, 250_000_000L),
                aeLock = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false,
                antibanding = names(ANTIBANDING, abModes),
                manualFocus = minFocus > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF),
                minFocusDist = minFocus,
                awb = names(AWB, awbModes).ifEmpty { listOf("auto") },
                awbLock = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false,
                fps = fpsRanges?.map { it.upper }?.filter { it >= 10 }?.distinct()?.sorted()
                    ?.ifEmpty { null } ?: listOf(30),
                fpsRanges = fpsRanges?.map { it.lower to it.upper } ?: emptyList(),
                stabilization = vstab.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON),
                ois = ois.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON),
                noise = names(NOISE, nr),
                edge = names(EDGE, edge),
                zoomMin = zoom?.minZoomRatio ?: 1f,
                zoomMax = zoom?.maxZoomRatio ?: 1f,
                hasFlash = info.hasFlashUnit(),
            )
        }
    }
}
