package com.factory.qcsnap

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.factory.qcsnap.databinding.ActivityMainBinding
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        SCAN_SN,
        READY_CAPTURE,
        REVIEW_PHOTO,
        COMPLETED
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var barcodeScanner: BarcodeScanner? = null

    private var modelName: String = "FS34_D0"
    private var totalPhotos: Int = 8
    private var currentStep: Int = 1
    private var currentSerial: String? = null
    private var phase: Phase = Phase.SCAN_SN
    private var isInCaptureMode: Boolean = false
    private var isScanningLocked: Boolean = false
    private var isCapturing: Boolean = false
    private var isExporting: Boolean = false
    private var torchEnabled: Boolean = false
    private var lastAnalyzeMs: Long = 0L
    private var reviewBitmap: Bitmap? = null

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Can cap quyen Camera", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cameraExecutor = Executors.newSingleThreadExecutor()
        ioExecutor = Executors.newSingleThreadExecutor()

        applySystemBarInsets()
        setupTapToFocus()
        setupScanAssistButtons()

        binding.btnStart.setOnClickListener {
            modelName = sanitizeName(binding.etModel.text.toString(), "MODEL")
            totalPhotos = binding.etTotalPhotos.text.toString().toIntOrNull()?.coerceIn(2, 100) ?: 8
            resetProductSession()
            isInCaptureMode = true
            binding.setupLayout.visibility = View.GONE
            binding.captureLayout.visibility = View.VISIBLE
            checkCameraAndStart()
        }

        binding.btnViewSnPhotos.setOnClickListener {
            val currentModel = sanitizeName(binding.etModel.text.toString(), "MODEL")
            openSnPickerDialog(currentModel)
        }

        binding.btnCurrentSnGallery.setOnClickListener {
            val sn = currentSerial ?: return@setOnClickListener
            openPhotoGridDialog(modelName, sn)
        }

        binding.btnBackSetup.setOnClickListener {
            isInCaptureMode = false
            isScanningLocked = false
            clearPreviewBitmap()
            deleteDraftFile()
            setTorchState(false)
            unbindCamera()
            binding.captureLayout.visibility = View.GONE
            binding.setupLayout.visibility = View.VISIBLE
        }

        binding.btnManualSn.setOnClickListener {
            isScanningLocked = true
            showSerialDialog(currentSerial ?: "", isFromScan = false)
        }

        binding.btnCaptureStep.setOnClickListener {
            if (isCapturing || currentSerial == null) return@setOnClickListener
            isCapturing = true
            binding.btnCaptureStep.isEnabled = false
            val draftFile = getDraftFile()
            val options = ImageCapture.OutputFileOptions.Builder(draftFile).build()
            imageCapture?.takePicture(
                options,
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        isCapturing = false
                        binding.btnCaptureStep.isEnabled = true
                        showReview(draftFile)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        isCapturing = false
                        binding.btnCaptureStep.isEnabled = true
                        Toast.makeText(this@MainActivity, "Loi chup: ${exception.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }

        binding.btnRetake.setOnClickListener {
            clearPreviewBitmap()
            deleteDraftFile()
            phase = Phase.READY_CAPTURE
            updateUi()
        }

        binding.btnConfirmOk.setOnClickListener {
            val sn = currentSerial ?: return@setOnClickListener
            val draftFile = getDraftFile()
            if (!draftFile.exists()) return@setOnClickListener

            binding.btnConfirmOk.isEnabled = false
            val stepToSave = currentStep
            ioExecutor.execute {
                val targetFile = getStepFile(sn, stepToSave)
                targetFile.parentFile?.mkdirs()
                draftFile.copyTo(targetFile, overwrite = true)
                draftFile.delete()
                runOnUiThread {
                    binding.btnConfirmOk.isEnabled = true
                    clearPreviewBitmap()
                    Toast.makeText(this, "Da luu ${targetFile.name}", Toast.LENGTH_SHORT).show()
                    advanceAfterSave()
                }
            }
        }

        binding.btnComplete.setOnClickListener {
            Toast.makeText(this, "Hoan tat SN: $currentSerial", Toast.LENGTH_SHORT).show()
            resetProductSession()
        }

        binding.btnExportZip.setOnClickListener {
            if (isExporting) return@setOnClickListener
            val currentModel = sanitizeName(binding.etModel.text.toString(), "MODEL")
            val rootDir = File(getExternalFilesDir("QC_SNAP"), currentModel)
            if (!rootDir.exists() || rootDir.listFiles().isNullOrEmpty()) {
                Toast.makeText(this, "Chua co du lieu cua model $currentModel", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            isExporting = true
            binding.btnExportZip.isEnabled = false
            binding.btnExportZip.text = "Dang nen ZIP..."

            ioExecutor.execute {
                val exportDir = getExternalFilesDir("Exports")
                exportDir?.mkdirs()
                exportDir?.listFiles()?.forEach { old ->
                    if (old.isFile && old.extension.equals("zip", true)) old.delete()
                }

                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                val zipName = "QC_${currentModel}_$stamp.zip"
                val zipFile = File(exportDir, zipName)
                ZipExporter.zipDirectory(rootDir, zipFile)
                val result = saveZipToPublicDownloads(zipFile, zipName)

                val cleanedSource = if (result.savedPath != null) {
                    rootDir.deleteRecursively()
                } else {
                    false
                }

                runOnUiThread {
                    isExporting = false
                    binding.btnExportZip.isEnabled = true
                    binding.btnExportZip.text = "Xuat - Gui file .ZIP cho Leader"

                    val msg = result.savedPath?.let { path ->
                        if (cleanedSource) {
                            "Da luu $path va xoa anh goc (Cut xong la sach)"
                        } else {
                            "Da luu $path (de copy qua cap)"
                        }
                    } ?: "Da tao ZIP (loi luu bo nho may: ${result.error ?: "khong ro"})"

                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    if (cleanedSource && sanitizeName(binding.etModel.text.toString(), "MODEL") == currentModel) {
                        resetProductSession()
                    }
                    shareZipFile(zipFile)
                }
            }
        }
    }

    private fun setupScanAssistButtons() {
        binding.btnZoom1x.setOnClickListener { applyZoom(1.0f) }
        binding.btnZoom2x.setOnClickListener { applyZoom(2.0f) }
        binding.btnZoom3x.setOnClickListener { applyZoom(3.0f) }
        binding.btnTorch.setOnClickListener { setTorchState(!torchEnabled) }
    }

    private fun applyZoom(desiredRatio: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        val target = desiredRatio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        cam.cameraControl.setZoomRatio(target)
        highlightZoomButton(target)
        Toast.makeText(this, String.format(Locale.US, "Zoom %.1fx", target), Toast.LENGTH_SHORT).show()
    }

    private fun highlightZoomButton(activeRatio: Float) {
        val activeColor = Color.parseColor("#2563EB")
        val inactiveColor = Color.parseColor("#1E293B")
        binding.btnZoom1x.setBackgroundColor(if (activeRatio < 1.5f) activeColor else inactiveColor)
        binding.btnZoom2x.setBackgroundColor(if (activeRatio in 1.5f..2.5f) activeColor else inactiveColor)
        binding.btnZoom3x.setBackgroundColor(if (activeRatio > 2.5f) activeColor else inactiveColor)
    }

    private fun setTorchState(enabled: Boolean) {
        torchEnabled = enabled
        camera?.cameraControl?.enableTorch(enabled)
        binding.btnTorch.text = if (enabled) "Den: ON" else "Den: OFF"
    }

    private fun unbindCamera() {
        cameraProvider?.unbindAll()
        camera = null
        imageCapture = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        binding.previewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP && isInCaptureMode && phase != Phase.REVIEW_PHOTO) {
                val cam = camera ?: return@setOnTouchListener false
                val factory = binding.previewView.meteringPointFactory
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                )
                    .setAutoCancelDuration(4, TimeUnit.SECONDS)
                    .build()

                cam.cameraControl.startFocusAndMetering(action)
                view.performClick()
                Toast.makeText(this, "Dang lay net...", Toast.LENGTH_SHORT).show()
                return@setOnTouchListener true
            }
            false
        }
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var inSampleSize = 1
        while (bounds.outHeight / inSampleSize > reqHeight || bounds.outWidth / inSampleSize > reqWidth) {
            inSampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        return raw.trim()
            .ifEmpty { fallback }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
    }

    private fun openSnPickerDialog(model: String) {
        ioExecutor.execute {
            val modelDir = File(getExternalFilesDir("QC_SNAP"), model)
            val snDirs = modelDir.listFiles { file -> file.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()

            val items = snDirs.map { dir ->
                val count = dir.listFiles { f -> f.isFile && f.extension.equals("jpg", true) }?.size ?: 0
                dir.name to "${dir.name} ($count anh)"
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (items.isEmpty()) {
                    Toast.makeText(this, "Chua co SN nao cho model $model", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val labels = items.map { it.second }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Chon SN - Model: $model")
                    .setItems(labels) { _, which ->
                        openPhotoGridDialog(model, items[which].first)
                    }
                    .setNegativeButton("Dong", null)
                    .show()
            }
        }
    }

    private fun openPhotoGridDialog(model: String, sn: String) {
        val snDir = File(getExternalFilesDir("QC_SNAP"), "$model/$sn")
        val photos = snDir.listFiles { f -> f.isFile && f.extension.equals("jpg", true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        if (photos.isEmpty()) {
            Toast.makeText(this, "SN $sn chua co anh", Toast.LENGTH_SHORT).show()
            return
        }

        val density = resources.displayMetrics.density
        val pad = (8 * density).toInt()
        val thumbSize = (resources.displayMetrics.widthPixels - pad * 5) / 2

        val scrollView = ScrollView(this)
        val grid = GridLayout(this).apply {
            columnCount = 2
            setPadding(pad, pad, pad, pad)
        }
        scrollView.addView(grid)

        val decodedBitmaps = mutableListOf<Bitmap>()
        var dialogDismissed = false

        val slots = photos.map { file ->
            val itemLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad / 2, pad / 2, pad / 2, pad)
            }
            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#1E293B"))
                setOnClickListener { openSinglePhotoDialog(file) }
            }
            val tvName = TextView(this).apply {
                text = file.name
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
                setPadding(0, (4 * density).toInt(), 0, 0)
            }
            itemLayout.addView(imageView)
            itemLayout.addView(tvName)
            grid.addView(itemLayout)
            file to imageView
        }

        AlertDialog.Builder(this)
            .setTitle("SN: $sn (${photos.size} anh)")
            .setView(scrollView)
            .setPositiveButton("Dong", null)
            .setOnDismissListener {
                dialogDismissed = true
                slots.forEach { it.second.setImageDrawable(null) }
                decodedBitmaps.forEach { bmp ->
                    if (!bmp.isRecycled) bmp.recycle()
                }
                decodedBitmaps.clear()
            }
            .show()

        ioExecutor.execute {
            for ((file, imageView) in slots) {
                if (dialogDismissed) break
                val thumb = decodeSampledBitmap(file, thumbSize, thumbSize) ?: continue
                runOnUiThread {
                    if (dialogDismissed || isFinishing || isDestroyed) {
                        if (!thumb.isRecycled) thumb.recycle()
                    } else {
                        decodedBitmaps.add(thumb)
                        imageView.setImageBitmap(thumb)
                    }
                }
            }
        }
    }

    private fun openSinglePhotoDialog(photoFile: File) {
        val dm = resources.displayMetrics
        val bitmap = decodeSampledBitmap(photoFile, dm.widthPixels, dm.heightPixels)
        val imageView = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            val pad = (12 * dm.density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        AlertDialog.Builder(this)
            .setTitle(photoFile.name)
            .setView(imageView)
            .setPositiveButton("Dong", null)
            .setOnDismissListener {
                imageView.setImageDrawable(null)
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            }
            .show()
    }

    private data class SaveResult(val savedPath: String?, val error: String?)

    private fun saveZipToPublicDownloads(sourceZip: File, fileName: String): SaveResult {
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/QC_SNAP"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return SaveResult(null, "insert MediaStore tra ve null")

                resolver.openOutputStream(uri)?.use { out ->
                    sourceZip.inputStream().use { input -> input.copyTo(out) }
                } ?: return SaveResult(null, "khong mo duoc output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                SaveResult("$relPath/$fileName", null)
            } catch (e: Exception) {
                SaveResult(null, e.message ?: e.javaClass.simpleName)
            }
        } else {
            return try {
                @Suppress("DEPRECATION")
                val dlDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "QC_SNAP"
                )
                dlDir.mkdirs()
                val outFile = File(dlDir, fileName)
                sourceZip.copyTo(outFile, overwrite = true)
                MediaScannerConnection.scanFile(this, arrayOf(outFile.absolutePath), null, null)
                SaveResult(outFile.absolutePath, null)
            } catch (e: Exception) {
                SaveResult(null, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun applySystemBarInsets() {
        val topBase = binding.topBar.paddingTop
        val bottomBase = binding.bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                maxOf(topBase, bars.top + 8),
                binding.topBar.paddingRight,
                10
            )
            binding.bottomBar.setPadding(
                binding.bottomBar.paddingLeft,
                12,
                binding.bottomBar.paddingRight,
                maxOf(bottomBase, bars.bottom + 24)
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootLayout)
    }

    private fun shareZipFile(zipFile: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", zipFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Gui file ZIP cho Leader"))
    }

    private fun resetProductSession() {
        clearPreviewBitmap()
        deleteDraftFile()
        currentStep = 1
        currentSerial = null
        phase = Phase.SCAN_SN
        isScanningLocked = false
        isCapturing = false
        updateUi()
    }

    private fun checkCameraAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val ratio4To3 = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(
                            AspectRatio.RATIO_4_3,
                            AspectRatioStrategy.FALLBACK_RULE_AUTO
                        )
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(ratio4To3)
                    .build()
                    .also {
                        it.setSurfaceProvider(binding.previewView.surfaceProvider)
                    }

                val captureResolution = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(
                            AspectRatio.RATIO_4_3,
                            AspectRatioStrategy.FALLBACK_RULE_AUTO
                        )
                    )
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(2400, 1800),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(captureResolution)
                    .setJpegQuality(92)
                    .build()

                val analysisResolution = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(
                            AspectRatio.RATIO_4_3,
                            AspectRatioStrategy.FALLBACK_RULE_AUTO
                        )
                    )
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1440),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()

                val scannerOptions = BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(
                        Barcode.FORMAT_CODE_128,
                        Barcode.FORMAT_CODE_39,
                        Barcode.FORMAT_CODE_93,
                        Barcode.FORMAT_DATA_MATRIX,
                        Barcode.FORMAT_QR_CODE
                    )
                    .build()

                barcodeScanner?.close()
                val scanner = BarcodeScanning.getClient(scannerOptions)
                barcodeScanner = scanner

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisResolution)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    val mediaImage = imageProxy.image
                    val now = System.currentTimeMillis()
                    if (
                        mediaImage != null &&
                        isInCaptureMode &&
                        phase == Phase.SCAN_SN &&
                        !isScanningLocked &&
                        now - lastAnalyzeMs >= 120L
                    ) {
                        lastAnalyzeMs = now
                        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                        scanner.process(input)
                            .addOnSuccessListener { barcodes ->
                                val raw = barcodes
                                    .filter { !it.rawValue.isNullOrBlank() }
                                    .maxByOrNull { b ->
                                        val rect = b.boundingBox ?: return@maxByOrNull 0
                                        rect.width() * rect.height()
                                    }
                                    ?.rawValue
                                    ?.trim()

                                if (!raw.isNullOrEmpty() && isInCaptureMode && phase == Phase.SCAN_SN && !isScanningLocked) {
                                    isScanningLocked = true
                                    runOnUiThread {
                                        if (isInCaptureMode && phase == Phase.SCAN_SN && !isFinishing && !isDestroyed) {
                                            showSerialDialog(raw, isFromScan = true)
                                        } else {
                                            isScanningLocked = false
                                        }
                                    }
                                }
                            }
                            .addOnCompleteListener { imageProxy.close() }
                    } else {
                        imageProxy.close()
                    }
                }

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture,
                    analysis
                )
                highlightZoomButton(camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1.0f)
            } catch (e: Exception) {
                Toast.makeText(this, "Loi khoi dong camera: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showSerialDialog(initialSn: String, isFromScan: Boolean) {
        val editText = EditText(this).apply {
            setText(initialSn)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(if (isFromScan) "Xac nhan Serial (SN)" else "Nhap / Sua Serial (SN)")
            .setView(editText)
            .setCancelable(false)
            .setNegativeButton(if (isFromScan) "Quet lai" else "Huy") { _, _ ->
                isScanningLocked = false
            }
            .setPositiveButton("OK -> Doi thu muc & Chup anh 1") { _, _ ->
                val clean = sanitizeName(editText.text.toString(), "")
                if (clean.isEmpty() || isCapturing) {
                    isScanningLocked = false
                    return@setPositiveButton
                }
                currentSerial = clean
                val snDir = File(getExternalFilesDir("QC_SNAP"), "$modelName/$clean")
                snDir.mkdirs()

                val labelFile = getStepFile(clean, 1)
                val options = ImageCapture.OutputFileOptions.Builder(labelFile).build()
                isCapturing = true
                imageCapture?.takePicture(
                    options,
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            isCapturing = false
                            currentStep = 2
                            phase = if (currentStep > totalPhotos) Phase.COMPLETED else Phase.READY_CAPTURE
                            updateUi()
                        }

                        override fun onError(exception: ImageCaptureException) {
                            isCapturing = false
                            isScanningLocked = false
                            Toast.makeText(this@MainActivity, "Loi luu anh Label: ${exception.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
            .show()
    }

    private fun showReview(draftFile: File) {
        val dm = resources.displayMetrics
        clearPreviewBitmap()
        val bitmap = decodeSampledBitmap(draftFile, dm.widthPixels, dm.heightPixels)
        reviewBitmap = bitmap
        binding.ivPreviewDraft.setImageBitmap(bitmap)
        phase = Phase.REVIEW_PHOTO
        updateUi()
    }

    private fun clearPreviewBitmap() {
        binding.ivPreviewDraft.setImageDrawable(null)
        reviewBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        reviewBitmap = null
    }

    private fun advanceAfterSave() {
        if (currentStep >= totalPhotos) {
            phase = Phase.COMPLETED
        } else {
            currentStep++
            phase = Phase.READY_CAPTURE
        }
        updateUi()
    }

    private fun getStepFile(sn: String, step: Int): File {
        val folder = File(getExternalFilesDir("QC_SNAP"), "$modelName/$sn")
        val name = if (step == 1) "01_Label.jpg" else String.format("%02d.jpg", step)
        return File(folder, name)
    }

    private fun getDraftFile(): File {
        return File(cacheDir, "qc_draft.jpg")
    }

    private fun deleteDraftFile() {
        val draft = getDraftFile()
        if (draft.exists()) draft.delete()
    }

    private fun updateUi() {
        val snText = currentSerial ?: "Chua quet"
        binding.tvStatus.text = "Model: $modelName | SN: $snText | Anh $currentStep/$totalPhotos"
        binding.btnCurrentSnGallery.visibility = if (currentSerial != null) View.VISIBLE else View.GONE

        binding.scanFrame.visibility = if (phase == Phase.SCAN_SN) View.VISIBLE else View.GONE
        binding.scanControlsLayout.visibility = if (phase == Phase.SCAN_SN) View.VISIBLE else View.GONE
        binding.ivPreviewDraft.visibility = if (phase == Phase.REVIEW_PHOTO) View.VISIBLE else View.GONE
        binding.reviewControlsLayout.visibility = if (phase == Phase.REVIEW_PHOTO) View.VISIBLE else View.GONE
        binding.btnCaptureStep.visibility = if (phase == Phase.READY_CAPTURE) View.VISIBLE else View.GONE
        binding.btnComplete.visibility = if (phase == Phase.COMPLETED) View.VISIBLE else View.GONE

        binding.btnCaptureStep.text = "Chup anh thu $currentStep"
    }

    override fun onDestroy() {
        super.onDestroy()
        isInCaptureMode = false
        unbindCamera()
        clearPreviewBitmap()
        deleteDraftFile()
        barcodeScanner?.close()
        barcodeScanner = null
        cameraExecutor.shutdown()
        ioExecutor.shutdown()
    }
}
