package com.vaultflow.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera2 QR scanner (Slice 7c): back camera -> TextureView preview + YUV ImageReader -> [QrLumaDecoder].
 * Camera2 directly instead of CameraX (no extra artifacts at all; ZXing core is the only new dependency).
 * Frames stay in memory, are never stored, and only the first decoded text is reported (once).
 */
class Camera2QrScanner(
    private val context: Context,
    private val onDecoded: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("vf-qr").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val decoder = QrLumaDecoder()
    private val done = AtomicBoolean(false)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    /** Picks the back camera and a YUV size near 1280x720 (or null if there is no usable camera). */
    val choice: Pair<String, Size>? = runCatching { chooseCamera() }.getOrNull()

    private fun chooseCamera(): Pair<String, Size>? {
        val mgr = context.getSystemService(CameraManager::class.java)
        val id = mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: mgr.cameraIdList.firstOrNull() ?: return null
        val map = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width <= 1920 && it.height <= 1080 }.orEmpty()
        val size = sizes.minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) } ?: return null
        return id to size
    }

    fun start(texture: SurfaceTexture) {
        val (id, size) = choice ?: return onError("No camera available")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return onError("Camera permission denied")
        }
        texture.setDefaultBufferSize(size.width, size.height)
        val preview = Surface(texture)
        val ir = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
        ir.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
        val mgr = context.getSystemService(CameraManager::class.java)
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(ir.surface))
                device.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(preview)
                                addTarget(ir.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }.build()
                            runCatching { s.setRepeatingRequest(req, null, handler) }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) = onError("Camera configuration failed")
                    }),
                )
            }
            override fun onDisconnected(device: CameraDevice) = device.close()
            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                onError("Camera error $error")
            }
        }, handler)
    }

    private fun onFrame(r: ImageReader) {
        val image = r.acquireLatestImage() ?: return
        try {
            if (done.get()) return
            val plane = image.planes[0]
            val buf = plane.buffer
            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
            val text = decoder.decode(bytes, plane.rowStride, image.width, image.height) ?: return
            if (done.compareAndSet(false, true)) ContextCompat.getMainExecutor(context).execute { onDecoded(text) }
        } finally {
            image.close()
        }
    }

    fun stop() {
        done.set(true)
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        session = null
        camera = null
        reader = null
        thread.quitSafely()
    }

    companion object {
        fun textureListener(onAvailable: (SurfaceTexture) -> Unit) = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = onAvailable(surface)
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }
}
