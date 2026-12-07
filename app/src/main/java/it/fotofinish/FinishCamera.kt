package it.fotofinish

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors

/**
 * Modalità FOTOFINISH: Preview + ImageAnalysis (striscia) + VideoCapture (video, 720p).
 * Se il telefono non supporta la combinazione, ripiega su Preview + analisi (solo striscia).
 * Modalità SOLO VIDEO: Preview + VideoCapture (Full HD se disponibile, per leggere i pettorali).
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class FinishCamera(private val ctx: Context) {
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var videoCapture: VideoCapture<Recorder>? = null
    private var active: Recording? = null
    private var finalizeCb: (() -> Unit)? = null

    @Volatile var realtimeSource = true; private set
    val videoAvailable: Boolean get() = videoCapture != null

    /** Da sommare ai timestamp del sensore per ottenere elapsedRealtime. */
    fun timestampConversion(): Long =
        if (realtimeSource) 0L else Clock.now() - System.nanoTime()

    fun bind(
        owner: LifecycleOwner,
        view: PreviewView,
        analyzer: ImageAnalysis.Analyzer,
        targetFps: Int,
        withAnalysis: Boolean = true,
        onInfo: (String) -> Unit,
    ) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val range = pickFpsRange(targetFps)
            detectTimestampSource()

            val pb = Preview.Builder().setTargetResolution(Size(1280, 720))
            val ab = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            val quality = if (withAnalysis) Quality.HD else Quality.FHD
            val rec = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
                ).build()
            val vb = VideoCapture.Builder(rec)

            if (range != null) {
                Camera2Interop.Extender(pb).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                Camera2Interop.Extender(ab).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                Camera2Interop.Extender(vb).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }

            val preview = pb.build().also { it.setSurfaceProvider(view.surfaceProvider) }
            val analysis = if (withAnalysis) ab.build().also { it.setAnalyzer(analysisExecutor, analyzer) } else null
            val video = vb.build()

            val base = mutableListOf<UseCase>(preview)
            if (analysis != null) base.add(analysis)

            provider.unbindAll()
            var withVideo = true
            try {
                provider.bindToLifecycle(
                    owner, CameraSelector.DEFAULT_BACK_CAMERA, *(base + video).toTypedArray()
                )
                videoCapture = video
            } catch (e: Exception) {
                Log.w("FinishCamera", "Combinazione di casi d'uso non supportata: ${e.message}")
                withVideo = false
                videoCapture = null
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *base.toTypedArray())
            }
            val modeTxt = when {
                withAnalysis && withVideo -> "video + striscia"
                withAnalysis -> "SOLO striscia (video non supportato)"
                withVideo -> "SOLO VIDEO"
                else -> "ERRORE: video non supportato su questo telefono"
            }
            onInfo(
                "Camera: target ${range ?: "predefinito"} fps, $modeTxt" +
                    (if (realtimeSource) "" else ", timestamp non-REALTIME (convertiti)")
            )
        }, ContextCompat.getMainExecutor(ctx))
    }

    /** Avvia il video; restituisce l'istante locale della richiesta (±100-200 ms dal primo frame). */
    fun startVideo(file: File, onFinalize: () -> Unit = {}): Long {
        val vc = videoCapture ?: return Long.MIN_VALUE
        val opts = FileOutputOptions.Builder(file).build()
        val t = Clock.now()
        active = vc.output.prepareRecording(ctx, opts)
            .start(ContextCompat.getMainExecutor(ctx)) { ev ->
                if (ev is VideoRecordEvent.Finalize) {
                    finalizeCb?.invoke()
                    finalizeCb = null
                }
            }
        return t
    }

    fun stopVideo(onFinalized: () -> Unit) {
        val a = active
        if (a == null) {
            onFinalized(); return
        }
        finalizeCb = onFinalized
        a.stop()
        active = null
    }

    private fun backCameraId(cm: CameraManager): String? =
        cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }

    private fun detectTimestampSource() {
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = backCameraId(cm) ?: return
            realtimeSource = cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        } catch (_: Exception) {
        }
    }

    private fun pickFpsRange(target: Int): Range<Int>? {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = backCameraId(cm) ?: return null
            val ranges = cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
            val exact = ranges.filter { it.upper == target }
            if (exact.isNotEmpty()) exact.maxByOrNull { it.lower }
            else ranges.filter { it.upper < target }.maxByOrNull { it.upper * 1000 + it.lower }
        } catch (_: Exception) {
            null
        }
    }
}
