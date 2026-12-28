package com.factory.qcsnap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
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

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    private var imageCapture: ImageCapture? = null
    private var modelName: String = "FS34_D0"
    private var totalPhotos: Int = 8
    private var currentStep: Int = 1
    private var currentSerial: String? = null
    private var isScanningLocked: Boolean = false
    private var isBurstRunning: Boolean = false
    private var isBurstPaused: Boolean = false

    private val handler = Handler(Looper.getMainLooper())

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Cần cấp quyền Camera", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cameraExecutor = Executors.newSingleThreadExecutor()

        binding.btnStart.setOnClickListener {
            modelName = binding.etModel.text.toString().trim().ifEmpty { "MODEL" }.replace(Regex("\\s+"), "_")
            totalPhotos = binding.etTotalPhotos.text.toString().toIntOrNull()?.coerceIn(2, 30) ?: 8
            resetProductSession()
            binding.setupLayout.visibility = View.GONE
            binding.captureLayout.visibility = View.VISIBLE
            checkCameraAndStart()
        }

        binding.btnBackSetup.setOnClickListener {
            isBurstRunning = false
            isBurstPaused = false
            handler.removeCallbacksAndMessages(null)
            binding.captureLayout.visibility = View.GONE
            binding.setupLayout.visibility = View.VISIBLE
        }

        binding.btnPauseResume.setOnClickListener {
            if (currentSerial == null) return@setOnClickListener
            isBurstPaused = !isBurstPaused
            binding.btnPauseResume.text = if (isBurstPaused) "▶ Chụp tiếp" else "⏸ Tạm dừng"
            if (!isBurstPaused && !isBurstRunning) {
                runAutoBurstCapture()
            }
        }

        binding.btnManualSn.setOnClickListener {
            showSerialDialog(currentSerial ?: "", isFromScan = false)
        }

        binding.btnExportZip.setOnClickListener {
            val currentModel = binding.etModel.text.toString().trim().ifEmpty { "MODEL" }.replace(Regex("\\s+"), "_")
            val rootDir = File(getExternalFilesDir("QC_SNAP"), currentModel)
            if (!rootDir.exists() || rootDir.listFiles().isNullOrEmpty()) {
                Toast.makeText(this, "Chưa có dữ liệu của model $currentModel", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val zipFile = File(getExternalFilesDir("Exports"), "QC_${currentModel}_$stamp.zip")
            zipFile.parentFile?.mkdirs()
            ZipExporter.zipDirectory(rootDir, zipFile)
            shareZipFile(zipFile)
        }
    }

    private fun shareZipFile(zipFile: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", zipFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Gửi file ZIP cho Leader"))
    }

    private fun resetProductSession() {
        currentStep = 1
        currentSerial = null
        isScanningLocked = false
        isBurstRunning = false
        isBurstPaused = false
        handler.removeCallbacksAndMessages(null)
        binding.btnComplete.visibility = View.GONE
        binding.btnPauseResume.text = "⏸ Tạm dừng"
        updateStepUi()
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
                if (mediaImage != null && currentStep == 1 && currentSerial == null && !isScanningLocked) {
                    val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                    scanner.process(input)
                        .addOnSuccessListener { barcodes ->
                            val raw = barcodes.firstOrNull()?.rawValue?.trim()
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
            .setTitle(if (isFromScan) "Xác nhận Serial (SN)" else "Nhập / Sửa Serial (SN)")
            .setView(editText)
            .setCancelable(false)
            .setNegativeButton(if (isFromScan) "Quét lại" else "Hủy") { _, _ ->
                if (isFromScan) isScanningLocked = false
            }
            .setPositiveButton("OK → Tự chụp 2..$totalPhotos") { _, _ ->
                val clean = editText.text.toString().trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                if (clean.isEmpty()) {
                    isScanningLocked = false
                    return@setPositiveButton
                }
                val firstTime = currentSerial == null
                currentSerial = clean
                if (firstTime) {
                    capturePhotoForStep(1) {
                        currentStep = 2
                        isBurstPaused = false
                        updateStepUi()
                        runAutoBurstCapture()
                    }
                } else {
                    updateStepUi()
                }
            }
            .show()
    }

    private fun runAutoBurstCapture() {
        if (isBurstRunning || isBurstPaused) return
        isBurstRunning = true

        fun captureNext() {
            if (isBurstPaused) {
                isBurstRunning = false
                return
            }
            if (currentStep > totalPhotos) {
                isBurstRunning = false
                binding.btnComplete.visibility = View.VISIBLE
                binding.btnComplete.setOnClickListener {
                    Toast.makeText(this, "Đã xong SN: $currentSerial", Toast.LENGTH_SHORT).show()
                    resetProductSession()
                }
                return
            }
            updateStepUi()
            capturePhotoForStep(currentStep) {
                currentStep++
                handler.postDelayed({ captureNext() }, 700)
            }
        }
        captureNext()
    }

    private fun capturePhotoForStep(step: Int, onSaved: () -> Unit) {
        val sn = currentSerial ?: return
        val folder = File(getExternalFilesDir("QC_SNAP"), "$modelName/$sn").apply { mkdirs() }
        val fileName = if (step == 1) "01_Label.jpg" else String.format("%02d.jpg", step)
        val outFile = File(folder, fileName)

        val options = ImageCapture.OutputFileOptions.Builder(outFile).build()
        imageCapture?.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    runOnUiThread { onSaved() }
                }
                override fun onError(exception: ImageCaptureException) {
                    runOnUiThread {
                        isBurstRunning = false
                        Toast.makeText(this@MainActivity, "Lỗi chụp: ${exception.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    private fun updateStepUi() {
        binding.tvStatus.text = "Model: $modelName | SN: ${currentSerial ?: "Chưa quét"} | Ảnh $currentStep/$totalPhotos"
        binding.scanFrame.visibility = if (currentStep == 1 && currentSerial == null) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        super.onDestroy()
        isBurstRunning = false
        handler.removeCallbacksAndMessages(null)
        cameraExecutor.shutdown()
    }
}
