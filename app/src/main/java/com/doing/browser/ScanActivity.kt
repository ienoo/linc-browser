package com.doing.browser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Size
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.doing.browser.databinding.ActivityScanBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 扫一扫。
 *
 * 取景用 CameraX，解码只用 ZXing 的 core（不带它的界面），
 * 这样扫码页的样式和浏览器本体是同一套，不会突然冒出一个横屏老式取景框。
 *
 * 识别有两种入口：相机实时帧，以及相册里的图片——后者在相机不可用或被拒权限时仍然能用。
 */
class ScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RESULT = "scan_result"

        /** 单帧解码上限：太大反而慢，720p 足够扫中近距离的码 */
        private val ANALYSIS_SIZE = Size(1280, 720)

        /** 相册图片的最长边，超过就降采样，避免 OOM */
        private const val MAX_IMAGE_EDGE = 1600
    }

    private lateinit var binding: ActivityScanBinding

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** 相册解码单独一个线程，避免和相机帧抢队列，也不卡主线程 */
    private val imageExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** MultiFormatReader 不是线程安全的，相机帧和相册可能同时进来 */
    private val readerLock = Any()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null

    /** 正在解码一帧，避免帧堆积 */
    private var decoding = false

    /** 已经出结果，后续帧不再处理 */
    @Volatile
    private var handled = false

    private var torchOn = false

    /** 相机是否真的起来了；决定提示语复位成哪一句 */
    private var cameraReady = false

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8",
                DecodeHintType.POSSIBLE_FORMATS to listOf(
                    BarcodeFormat.QR_CODE,
                    BarcodeFormat.DATA_MATRIX,
                    BarcodeFormat.CODE_128,
                    BarcodeFormat.CODE_39,
                    BarcodeFormat.EAN_13,
                    BarcodeFormat.EAN_8,
                    BarcodeFormat.UPC_A,
                    BarcodeFormat.UPC_E,
                    BarcodeFormat.ITF
                )
            )
        )
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                onPermissionDenied()
            }
        }

    private val galleryLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) decodeImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnClose.setOnClickListener { finish() }
        binding.btnGallery.setOnClickListener { pickImage() }
        binding.btnTorch.setOnClickListener { toggleTorch() }

        when {
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED -> startCamera()
            else -> permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------------------------------------------------------------- 相机

    private fun startCamera() {
        binding.tvHint.setText(R.string.scan_initializing)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                cameraProvider = future.get()
                bindUseCases()
            } catch (e: Exception) {
                showCameraUnavailable(R.string.scan_camera_unavailable)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        if (!provider.hasCamera(selector)) {
            showCameraUnavailable(R.string.scan_no_camera)
            return
        }

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(binding.previewView.surfaceProvider)
        }

        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    ANALYSIS_SIZE,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor) { proxy -> analyzeFrame(proxy) }

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, analysis)
            cameraReady = true
            binding.tvHint.setText(R.string.scan_hint)
        } catch (e: Exception) {
            showCameraUnavailable(R.string.scan_camera_unavailable)
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        try {
            if (handled || decoding) return
            decoding = true
            val text = decodeYuv(proxy)
            if (!text.isNullOrEmpty()) onDecoded(text)
        } catch (e: Exception) {
            // 单帧解码失败属于常态，直接丢掉看下一帧
        } finally {
            decoding = false
            proxy.close()
        }
    }

    /** 取出 Y 平面（灰度），按传感器方向旋正，再交给 ZXing */
    private fun decodeYuv(proxy: ImageProxy): String? {
        val plane = proxy.planes.firstOrNull() ?: return null
        val width = proxy.width
        val height = proxy.height
        if (width <= 1 || height <= 1) return null

        val buffer = plane.buffer
        buffer.rewind()
        val rowStride = plane.rowStride
        val raw = ByteArray(width * height)

        if (rowStride == width) {
            buffer.get(raw, 0, minOf(buffer.remaining(), raw.size))
        } else {
            // 有些机型每行末尾有对齐填充，必须逐行剔除，否则图像会错位
            val rowBuffer = ByteArray(rowStride)
            var offset = 0
            for (row in 0 until height) {
                val len = minOf(rowStride, buffer.remaining())
                if (len <= 0 || offset >= raw.size) break
                buffer.get(rowBuffer, 0, len)
                val copy = minOf(width, len, raw.size - offset)
                System.arraycopy(rowBuffer, 0, raw, offset, copy)
                offset += copy
            }
        }

        val rotated = rotate(raw, width, height, proxy.imageInfo.rotationDegrees)
        val source = PlanarYUVLuminanceSource(
            rotated.data,
            rotated.width,
            rotated.height,
            0,
            0,
            rotated.width,
            rotated.height,
            false
        )
        return decodeSource(source)
    }

    private class Rotated(val data: ByteArray, val width: Int, val height: Int)

    /** 严格按顺时针旋转灰度数组；ZXing 的 Planar 源不支持旋转，只能自己转 */
    private fun rotate(src: ByteArray, w: Int, h: Int, degrees: Int): Rotated = when (degrees) {
        90 -> {
            val dst = ByteArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    dst[x * h + (h - 1 - y)] = src[y * w + x]
                }
            }
            Rotated(dst, h, w)
        }

        180 -> {
            val dst = ByteArray(w * h)
            for (i in 0 until w * h) dst[w * h - 1 - i] = src[i]
            Rotated(dst, w, h)
        }

        270 -> {
            val dst = ByteArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    dst[(w - 1 - x) * h + y] = src[y * w + x]
                }
            }
            Rotated(dst, h, w)
        }

        else -> Rotated(src, w, h)
    }

    private fun decodeSource(source: LuminanceSource): String? = synchronized(readerLock) {
        try {
            reader.reset()
            val result = reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
            result.text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- 相册

    private fun pickImage() {
        try {
            galleryLauncher.launch("image/*")
        } catch (e: Exception) {
            toast(R.string.scan_image_failed)
        }
    }

    private fun decodeImage(uri: Uri) {
        binding.tvHint.setText(R.string.scan_reading_image)
        imageExecutor.execute {
            val bitmap = loadSampledBitmap(uri)
            if (bitmap == null) {
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    restoreHint()
                    toast(R.string.scan_image_failed)
                }
                return@execute
            }

            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            bitmap.recycle()

            val text = decodeSource(RGBLuminanceSource(w, h, pixels))
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                restoreHint()
                if (text == null) toast(R.string.scan_not_found) else onDecoded(text)
            }
        }
    }

    private fun restoreHint() {
        binding.tvHint.setText(if (cameraReady) R.string.scan_hint else R.string.scan_camera_unavailable)
    }

    private fun loadSampledBitmap(uri: Uri): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (bounds.outWidth / sample > MAX_IMAGE_EDGE || bounds.outHeight / sample > MAX_IMAGE_EDGE) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- 结果与交互

    private fun onDecoded(text: String) {
        if (handled) return
        handled = true
        runOnUiThread {
            binding.overlay.pause()
            vibrate()
            setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, text))
            finish()
        }
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        binding.btnTorch.alpha = if (torchOn) 1f else 0.5f
        toast(if (torchOn) R.string.scan_torch_on else R.string.scan_torch_off)
    }

    private fun vibrate() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            // 没有震动马达就算了，不影响扫码
        }
    }

    private fun onPermissionDenied() {
        binding.tvHint.setText(R.string.scan_permission_denied)
        val permanently = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.scan_permission_title)
            .setMessage(R.string.scan_permission_message)
            .setPositiveButton(R.string.scan_permission_grant) { _, _ ->
                if (permanently) openAppSettings()
                else permissionLauncher.launch(Manifest.permission.CAMERA)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        } catch (e: Exception) {
            // 系统设置打不开时保持当前页面，相册入口仍然可用
        }
    }

    private fun showCameraUnavailable(resId: Int) {
        cameraReady = false
        binding.tvHint.setText(resId)
        binding.btnTorch.isEnabled = false
        binding.btnTorch.alpha = 0.3f
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            // ignore
        }
        camera = null
        analysisExecutor.shutdown()
        imageExecutor.shutdown()
        super.onDestroy()
    }
}
