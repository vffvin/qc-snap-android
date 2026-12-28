package com.factory.qcsnap

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.factory.qcsnap.databinding.ActivityMainBinding
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        SCAN_SN,
        READY_CAPTURE,
        REVIEW_PHOTO,
        COMPLETED
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    private var imageCapture: ImageCapture? = null
    private var modelName: String = "FS34_D0"
    private var totalPhotos: Int = 8
    private var currentStep: Int = 1
    private var currentSerial: String? = null
    private var phase: Phase = Phase.SCAN_SN
    private var isScanningLocked: Boolean = false
    private var isCapturing: Boolean = false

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

        applySystemBarInsets()

        binding.btnStart.setOnClickListener {
            modelName = sanitizeName(binding.etModel.text.toString(), "MODEL")
            totalPhotos = binding.etTotalPhotos.text.toString().toIntOrNull()?.coerceIn(2, 30) ?: 8
            resetProductSession()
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
            clearPreviewBitmap()
            deleteDraftFile()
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
            val draftFile = getDraftFile()
            val options = ImageCapture.OutputFileOptions.Builder(draftFile).build()
            imageCapture?.takePicture(
                options,
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        isCapturing = false
                        showReview(draftFile)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        isCapturing = false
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

            val targetFile = getStepFile(sn, currentStep)
            targetFile.parentFile?.mkdirs()
            draftFile.copyTo(targetFile, overwrite = true)
            clearPreviewBitmap()
            draftFile.delete()

            Toast.makeText(this, "Da luu ${targetFile.name}", Toast.LENGTH_SHORT).show()
            advanceAfterSave()
        }

        binding.btnComplete.setOnClickListener {
            Toast.makeText(this, "Hoan tat SN: $currentSerial", Toast.LENGTH_SHORT).show()
            resetProductSession()
        }

        binding.btnExportZip.setOnClickListener {
            val currentModel = sanitizeName(binding.etModel.text.toString(), "MODEL")
            val rootDir = File(getExternalFilesDir("QC_SNAP"), currentModel)
            if (!rootDir.exists() || rootDir.listFiles().isNullOrEmpty()) {
                Toast.makeText(this, "Chua co du lieu cua model $currentModel", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val zipName = "QC_${currentModel}_$stamp.zip"
            val zipFile = File(getExternalFilesDir("Exports"), zipName)
            zipFile.parentFile?.mkdirs()
            ZipExporter.zipDirectory(rootDir, zipFile)

            val result = saveZipToPublicDownloads(zipFile, zipName)
            val msg = result.savedPath?.let { "Da luu $it (de copy qua cap)" }
                ?: "Da tao ZIP (loi luu bo nho may: ${result.error ?: "khong ro"})"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            shareZipFile(zipFile)
        }
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        return raw.trim().ifEmpty { fallback }.replace(Regex("\\s+"), "_")
    }

    private fun openSnPickerDialog(model: String) {
        val modelDir = File(getExternalFilesDir("QC_SNAP"), model)
        val snDirs = modelDir.listFiles { file -> file.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        if (snDirs.isEmpty()) {
            Toast.makeText(this, "Chua co SN nao cho model $model", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = snDirs.map { dir ->
            val count = dir.listFiles { f -> f.isFile && f.extension.equals("jpg", true) }?.size ?: 0
            "${dir.name} ($count anh)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Chon SN - Model: $model")
            .setItems(labels) { _, which ->
                openPhotoGridDialog(model, snDirs[which].name)
            }
            .setNegativeButton("Dong", null)
            .show()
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

        val decodedBitmaps = mutableListOf<android.graphics.Bitmap>()

        photos.forEach { file ->
            val itemLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad / 2, pad / 2, pad / 2, pad)
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val thumb = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (thumb != null) decodedBitmaps.add(thumb)

            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#1E293B"))
                setImageBitmap(thumb)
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
        }

        AlertDialog.Builder(this)
            .setTitle("SN: $sn (${photos.size} anh)")
            .setView(scrollView)
            .setPositiveButton("Dong", null)
            .setOnDismissListener {
                decodedBitmaps.forEach { bmp ->
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            .show()
    }

    private fun openSinglePhotoDialog(photoFile: File) {
        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        val bitmap = BitmapFactory.decodeFile(photoFile.absolutePath, opts)
        val imageView = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            val pad = (12 * resources.displayMetrics.density).toInt()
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val subPaths = listOf(
                "${Environment.DIRECTORY_DOWNLOADS}/QC_SNAP",
                Environment.DIRECTORY_DOWNLOADS
            )
            var lastError: String? = null
            for (relPath in subPaths) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                        put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri == null) {
                        lastError = "insert MediaStore tra ve null"
                        continue
                    }
                    val outputStream = resolver.openOutputStream(uri)
                    if (outputStream == null) {
                        lastError = "khong mo duoc output stream"
                        continue
                    }
                    outputStream.use { out ->
                        sourceZip.inputStream().use { input -> input.copyTo(out) }
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                    return SaveResult("$relPath/$fileName", null)
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                }
            }
            return SaveResult(null, lastError)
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
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            val scanner = BarcodeScanning.getClient()
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                val mediaImage = imageProxy.image
                if (mediaImage != null && phase == Phase.SCAN_SN && !isScanningLocked) {
                    val width = imageProxy.width
                    val height = imageProxy.height
                    val box = imageProxy.cropRect
                    val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                    scanner.process(input)
                        .addOnSuccessListener { barcodes ->
                            val matched = barcodes.firstOrNull { barcode ->
                                val raw = barcode.rawValue?.trim()
                                val rect = barcode.boundingBox
                                if (raw.isNullOrEmpty() || rect == null) return@firstOrNull false
                                val cx = rect.centerX()
                                val cy = rect.centerY()
                                val inCenterX = cx in (width / 6)..(width * 5 / 6)
                                val inCenterY = cy in (height / 4)..(height * 3 / 4)
                                inCenterX && inCenterY && box.contains(cx, cy)
                            }
                            val raw = matched?.rawValue?.trim()
                            if (!raw.isNullOrEmpty() && !isScanningLocked) {
                                isScanningLocked = true
                                runOnUiThread { showSerialDialog(raw, isFromScan = true) }
                            }
                        }
                        .addOnCompleteListener { imageProxy.close() }
                } else {
                    imageProxy.close()
                }
            }

            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis)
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
                val clean = editText.text.toString().trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                if (clean.isEmpty()) {
                    isScanningLocked = false
                    return@setPositiveButton
                }
                currentSerial = clean
                val snDir = File(getExternalFilesDir("QC_SNAP"), "$modelName/$clean")
                snDir.mkdirs()

                val labelFile = getStepFile(clean, 1)
                val options = ImageCapture.OutputFileOptions.Builder(labelFile).build()
                imageCapture?.takePicture(
                    options,
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            currentStep = 2
                            phase = if (currentStep > totalPhotos) Phase.COMPLETED else Phase.READY_CAPTURE
                            updateUi()
                        }

                        override fun onError(exception: ImageCaptureException) {
                            isScanningLocked = false
                            Toast.makeText(this@MainActivity, "Loi luu anh Label: ${exception.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
            .show()
    }

    private fun showReview(draftFile: File) {
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        val bitmap = BitmapFactory.decodeFile(draftFile.absolutePath, options)
        binding.ivPreviewDraft.setImageBitmap(bitmap)
        phase = Phase.REVIEW_PHOTO
        updateUi()
    }

    private fun clearPreviewBitmap() {
        binding.ivPreviewDraft.setImageDrawable(null)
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
        clearPreviewBitmap()
        deleteDraftFile()
        cameraExecutor.shutdown()
    }
}
