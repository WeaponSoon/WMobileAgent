package com.wmobile.agent.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private fun qrScanner(): BarcodeScanner = BarcodeScanning.getClient(
    BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrScannerScreen(
    onClose: () -> Unit,
    onResult: (String) -> Boolean,
    subtitle: String = "扫描电脑端“远程控制 → 显示配对二维码”",
    invalidMessage: String = "二维码内容无效，请扫描电脑端 WMobileAgent 的配对二维码",
    hint: String = "将电脑端配对二维码放入取景框，二维码包含中继地址、令牌与端到端密钥",
    backContentDescription: String = "返回连接设置",
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var error by remember { mutableStateOf<String?>(null) }
    val handled = remember { AtomicBoolean(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
        if (!granted) error = "未获得相机权限，可以从相册选择二维码图片"
    }
    LaunchedEffect(Unit) {
        if (!cameraGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    fun acceptRaw(raw: String) {
        if (handled.get()) return
        if (onResult(raw)) {
            handled.set(true)
        } else {
            error = invalidMessage
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            decodeQrFromUri(context, uri, mainExecutor, onSuccess = { raw -> acceptRaw(raw) }, onError = { message -> error = message })
        }
    }

    BackHandler { onClose() }

    Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("扫描配对二维码")
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backContentDescription)
                    }
                },
                actions = {
                    IconButton(onClick = { galleryLauncher.launch("image/*") }) {
                        Text("相册", style = MaterialTheme.typography.labelLarge)
                    }
                },
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (cameraGranted) {
                    CameraQrPreview(
                        lifecycleOwner = lifecycleOwner,
                        scanner = remember { qrScanner() },
                        handled = handled,
                        onRaw = { raw -> acceptRaw(raw) },
                        onError = { message -> error = message },
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(260.dp)
                            .border(3.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(18.dp)),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = "需要相机权限才能扫描二维码",
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("授权相机")
                        }
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(onClick = { galleryLauncher.launch("image/*") }) {
                            Text("从相册选择二维码图片")
                        }
                    }
                }
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = error ?: hint,
                            color = if (error != null) MaterialTheme.colorScheme.error else Color.White,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { galleryLauncher.launch("image/*") }) {
                            Text("从相册选择二维码图片")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraQrPreview(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    scanner: BarcodeScanner,
    handled: AtomicBoolean,
    onRaw: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var executor: ExecutorService? = null
    DisposableEffect(lifecycleOwner, scanner) {
        val exec = Executors.newSingleThreadExecutor()
        executor = exec
        var provider: ProcessCameraProvider? = null
        val disposed = AtomicBoolean(false)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (disposed.get()) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(exec) { imageProxy ->
                    analyzeQrFrame(imageProxy, scanner, handled, mainExecutor, onRaw, onError)
                }
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            } catch (t: Throwable) {
                onError("相机启动失败：${t.message ?: "未知错误"}，可从相册选择二维码图片")
            }
        }, mainExecutor)
        onDispose {
            disposed.set(true)
            runCatching { provider?.unbindAll() }
            runCatching { exec.shutdownNow() }
        }
    }
    AndroidView(
        factory = { previewView },
        modifier = Modifier.fillMaxSize(),
    )
    DisposableEffect(Unit) {
        onDispose { runCatching { scanner.close() } }
    }
}

private fun analyzeQrFrame(
    imageProxy: ImageProxy,
    scanner: BarcodeScanner,
    handled: AtomicBoolean,
    mainExecutor: java.util.concurrent.Executor,
    onRaw: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val mediaImage = imageProxy.image
    if (mediaImage == null || handled.get()) {
        imageProxy.close()
        return
    }
    val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
    scanner.process(input)
        .addOnSuccessListener { barcodes ->
            if (handled.get()) return@addOnSuccessListener
            val raw = barcodes.firstNotNullOfOrNull { barcode ->
                barcode.rawValue?.takeIf { it.isNotBlank() }
            } ?: return@addOnSuccessListener
            mainExecutor.execute {
                if (!handled.get()) onRaw(raw)
            }
        }
        .addOnFailureListener { error ->
            mainExecutor.execute { onError("二维码识别失败：${error.message ?: "未知错误"}") }
        }
        .addOnCompleteListener {
            runCatching { imageProxy.close() }
        }
}

private fun decodeQrFromUri(
    context: Context,
    uri: Uri,
    mainExecutor: java.util.concurrent.Executor,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val scanner = qrScanner()
    val image = try {
        InputImage.fromFilePath(context, uri)
    } catch (t: Throwable) {
        runCatching { scanner.close() }
        onError("无法读取图片：${t.message ?: "未知错误"}")
        return
    }
    scanner.process(image)
        .addOnSuccessListener { barcodes ->
            val raw = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf { value -> value.isNotBlank() } }
            mainExecutor.execute {
                if (raw == null) onError("图片中未识别到二维码") else onSuccess(raw)
            }
        }
        .addOnFailureListener { error ->
            mainExecutor.execute { onError("二维码识别失败：${error.message ?: "未知错误"}") }
        }
        .addOnCompleteListener {
            runCatching { scanner.close() }
        }
}
