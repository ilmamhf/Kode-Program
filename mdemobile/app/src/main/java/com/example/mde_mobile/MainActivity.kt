    package com.example.mde_mobile

    import android.Manifest
    import android.content.Context
    import android.content.Intent
    import android.graphics.*
    import android.net.Uri
    import android.os.Build
    import android.os.Bundle
    import android.os.VibrationEffect
    import android.os.Vibrator
    import android.provider.Settings
    import android.speech.tts.TextToSpeech
    import android.util.Log
    import androidx.activity.ComponentActivity
    import androidx.activity.compose.setContent
    import androidx.camera.core.*
    import androidx.camera.lifecycle.ProcessCameraProvider
    import androidx.camera.view.PreviewView
    import androidx.compose.animation.AnimatedVisibility
    import androidx.compose.animation.animateContentSize
    import androidx.compose.foundation.Image
    import androidx.compose.foundation.background
    import androidx.compose.foundation.layout.*
    import androidx.compose.material.icons.Icons
    import androidx.compose.material.icons.filled.CameraAlt
    import androidx.compose.material.icons.filled.GraphicEq
    import androidx.compose.material.icons.filled.Image
    import androidx.compose.material.icons.filled.Vibration
    import androidx.compose.material.icons.filled.Visibility
    import androidx.compose.material.icons.filled.VisibilityOff
    import androidx.compose.material3.*
    import androidx.compose.runtime.*
    import androidx.compose.ui.Alignment
    import androidx.compose.ui.Modifier
    import androidx.compose.ui.graphics.Color as ComposeColor
    import androidx.compose.ui.graphics.asImageBitmap
    import androidx.compose.ui.layout.ContentScale
    import androidx.compose.ui.platform.LocalContext
    import androidx.compose.ui.platform.LocalLifecycleOwner
    import androidx.compose.ui.text.font.FontWeight
    import androidx.compose.ui.text.style.TextAlign
    import androidx.compose.ui.unit.dp
    import androidx.compose.ui.unit.sp
    import androidx.compose.ui.viewinterop.AndroidView
    import androidx.core.content.ContextCompat
    import ai.onnxruntime.*
    import com.google.accompanist.permissions.*
    import kotlinx.coroutines.*
    import java.io.ByteArrayOutputStream
    import java.nio.FloatBuffer
    import java.util.Locale
    import java.util.concurrent.Executors
    import kotlin.math.abs
    import kotlin.system.measureTimeMillis
    import androidx.camera.core.resolutionselector.AspectRatioStrategy
    import androidx.camera.core.resolutionselector.ResolutionSelector
    import androidx.camera.core.resolutionselector.ResolutionStrategy
    // Hapus import NNAPI, kita tidak membutuhkannya
    // import java.util.EnumSet
    // import ai.onnxruntime.providers.NNAPIFlags
    import androidx.compose.ui.res.painterResource // <-- Tambahkan ini
    import com.example.mde_mobile.R // <-- Pastikan ini ada

    data class ModelState(
        val env: OrtEnvironment?,
        val session: OrtSession?,
        val isLoading: Boolean = true,
        val error: String? = null
    )

    data class AnalysisResult(
        val depthMap: Bitmap,
        val inferenceTime: Long,
        val distanceInMeters: Float,
        val sourceResolution: String // Kita pakai lagi resolusi
    )

    // --- FUNGSI HELPER CEPAT (OPTIMIZED) ---

    // (Versi cepat: hanya konversi, tanpa scaling)
    fun preprocessBitmap(bitmap: Bitmap): FloatBuffer {
        val W = bitmap.width // Harusnya 252
        val H = bitmap.height // Harusnya 252

        return FloatBuffer.allocate(3 * W * H)
            .apply {
                val pixels = IntArray(W * H);
                bitmap.getPixels(pixels, 0, W, 0, 0, W, H);
                val size = W * H;
                for (i in pixels.indices) {
                    val pixel = pixels[i]
                    put(i, Color.red(pixel) / 255f);
                    put(size + i, Color.green(pixel) / 255f);
                    put(2 * size + i, Color.blue(pixel) / 255f);
                };
                rewind()
            }
    }

    // (Tidak berubah)
    fun convertTensorToBitmap(tensor: OnnxTensor): Bitmap {
        val shape = tensor.info.shape;
        val dims = shape.size;
        val height = shape[dims - 2].toInt();
        val width = shape[dims - 1].toInt();
        val buffer = tensor.floatBuffer;
        var minVal = Float.MAX_VALUE;
        var maxVal = Float.MIN_VALUE; for (i in 0 until buffer.limit()) {
            val v = buffer.get(i); if (v < minVal) minVal = v; if (v > maxVal) maxVal = v; };
        val range = if (maxVal - minVal != 0f) (maxVal - minVal) else 1f;
        val pixels = IntArray(width * height); for (i in 0 until width * height) {
            val vv = (((buffer.get(i) - minVal) / range) * 255f).toInt().coerceIn(0, 255); pixels[i] =
                Color.rgb(vv, vv, vv); }; return Bitmap.createBitmap(
            width,
            height,
            Bitmap.Config.ARGB_8888
        ).apply { setPixels(pixels, 0, width, 0, 0, width, height) }
    }

    // (Tidak berubah)
    fun convertDepthValueToDistance(
        depthValue: Int,
        maxDistance: Float = 3.0f,
        minDistance: Float = 0.1f
    ): Float {
        if (depthValue <= 0) return maxDistance;
        val normalizedValue =
            depthValue / 255f; return maxDistance - (normalizedValue * (maxDistance - minDistance))
    }

    // (Tidak berubah)
    fun getAverageDepthInCenter(bitmap: Bitmap, size: Int = 10): Int {
        val centerX = bitmap.width / 2;
        val centerY = bitmap.height / 2;
        val startX = (centerX - size / 2).coerceAtLeast(0);
        val startY = (centerY - size / 2).coerceAtLeast(0);
        val endX = (centerX + size / 2).coerceAtMost(bitmap.width - 1);
        val endY = (centerY + size / 2).coerceAtMost(bitmap.height - 1);
        var sum = 0L;
        var count = 0; for (x in startX..endX) {
            for (y in startY..endY) {
                sum += Color.red(bitmap.getPixel(x, y)); count++; }
        }; return if (count > 0) (sum / count).toInt() else 0
    }

    // (Tidak berubah)
    fun calculateVibrationInterval(distance: Float): Long {
        return when {
            distance < 0.7f -> 500L; distance < 1.5f -> 1000L; else -> 3000L
        }
    }

    @OptIn(ExperimentalPermissionsApi::class)
    fun PermissionStatus.isPermanentlyDenied() = !isGranted && !shouldShowRationale

    // (Versi cepat: menggunakan cropRect)
    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    fun ImageProxy.toBitmap(): Bitmap? {
        val image = this.image ?: return null; if (image.format != ImageFormat.YUV_420_888) {
            return null
        };
        val y = image.planes[0].buffer;
        val u = image.planes[1].buffer;
        val v = image.planes[2].buffer;
        val ySize = y.remaining();
        val uSize = u.remaining();
        val vSize = v.remaining();
        val nv21 = ByteArray(ySize + uSize + vSize); y.get(nv21, 0, ySize); v.get(
            nv21,
            ySize,
            vSize
        ); u.get(nv21, ySize + vSize, uSize);

        val cropRect = this.cropRect // <-- PENTING

        return ByteArrayOutputStream().use {
            YuvImage(
                nv21,
                ImageFormat.NV21,
                this.width,
                this.height,
                null
            ).compressToJpeg(
                cropRect, // <-- Menggunakan cropRect
                100,
                it
            );
            BitmapFactory.decodeByteArray(it.toByteArray(), 0, it.size())
        }
    }

    // --------- UI & Activity ----------
    class MainActivity : ComponentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) = super.onCreate(savedInstanceState).also {
            setContent { MaterialTheme { RealtimeDepthScreen() } }
        }
    }

    @OptIn(ExperimentalPermissionsApi::class, ExperimentalMaterial3Api::class)
    @Composable
    fun RealtimeDepthScreen() {
        val context = LocalContext.current
        val cameraPermission = rememberPermissionState(Manifest.permission.CAMERA)
        var textToSpeech by remember { mutableStateOf<TextToSpeech?>(null) }
        val vibrator = remember { context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator }

        // --- STABILIZATION STATE (HYBRID METHOD) ---
        // 1. For Temporal Smoothing
        var previousSmoothedDistance by remember { mutableStateOf(0f) }
        val SMOOTHING_FACTOR = 0.3f // 30% New Data, 70% History

        // 2. For Lecturer's Safety Logic
        var stableDistance by remember { mutableStateOf<Float?>(null) }
        var lastResetTime by remember { mutableStateOf(System.currentTimeMillis()) }

        // Constants
        // We use 0.25 to handle float precision for the "0.2" requirement
        val STABILITY_THRESHOLD = 0.25f
        val RESET_INTERVAL = 60000L    // 60 Seconds
        // -------------------------------------------

        DisposableEffect(Unit) {
            textToSpeech = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    textToSpeech?.language = Locale("id", "ID")
                }
            }
            onDispose { textToSpeech?.stop(); textToSpeech?.shutdown() }
        }

        val modelState by produceState(initialValue = ModelState(null, null, true, null)) {
            runCatching {
                val env = OrtEnvironment.getEnvironment()
                // Ensure this filename matches your assets exactly
                val bytes = context.assets.open("depth_anything_v2_mobile_quantized.onnx").readBytes()
                val session = env.createSession(bytes)
                value = ModelState(env, session, false, null)
            }.onFailure {
                value = ModelState(null, null, false, it.message)
                Log.e("RealtimeDepthScreen", "GAGAL MEMUAT MODEL: $it", it)
            }
        }

        var analysisResult by remember { mutableStateOf<AnalysisResult?>(null) }
        var ttsStatus by remember { mutableStateOf("Idle") }
        var vibrationStatus by remember { mutableStateOf("Idle") }
        var depthMapAlpha by remember { mutableStateOf(0.85f) }
        var isFeedbackUIVisible by remember { mutableStateOf(true) }

        // --- FEEDBACK LOOP (TTS & VIBRATION) ---
        LaunchedEffect(Unit) {
            var lastTtsTime = 0L
            var lastVibrationTime = 0L
            var lastAnnouncedDistance: Float? = null
            val TTS_INTERVAL = 3000L
            val DISTANCE_CHANGE_THRESHOLD = 0.8f

            while (true) {
                // This 'currentResult' is already STABILIZED because we update it in onAnalyzed
                val currentResult = analysisResult
                if (currentResult == null) {
                    delay(200L)
                    continue
                }

                val now = System.currentTimeMillis()
                val newDistance = currentResult.distanceInMeters
                val lastDistance = lastAnnouncedDistance
                var ttsTriggeredInThisCycle = false

                // PRIORITAS 1: Cek Interupsi
                if (lastDistance != null && abs(newDistance - lastDistance) > DISTANCE_CHANGE_THRESHOLD) {
                    ttsTriggeredInThisCycle = true
                    lastTtsTime = now
                    lastAnnouncedDistance = newDistance
                    val distanceText = String.format("%.1f", newDistance)
                    textToSpeech?.speak(
                        "Objek di depan $distanceText meter",
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "tts_interrupt"
                    )
                    launch {
                        ttsStatus = "Interupsi!"
                        delay(2000L)
                        ttsStatus = "Idle"
                    }
                }

                // PRIORITAS 2: Cek Umpan Balik Rutin
                if (!ttsTriggeredInThisCycle) {
                    if (now - lastTtsTime > TTS_INTERVAL) {
                        lastTtsTime = now
                        lastAnnouncedDistance = newDistance
                        val distanceText = String.format("%.1f", newDistance)
                        textToSpeech?.speak(
                            "Objek di depan $distanceText meter",
                            TextToSpeech.QUEUE_FLUSH,
                            null,
                            "tts_routine"
                        )
                        launch {
                            ttsStatus = "Berbicara..."
                            delay(2000L)
                            ttsStatus = "Idle"
                        }
                    }
                }

                // Logika Getaran
                if (now - lastVibrationTime > calculateVibrationInterval(newDistance) && newDistance < 3.0f) {
                    lastVibrationTime = now
                    val vibrationDuration = 150L
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator.vibrate(
                            VibrationEffect.createOneShot(
                                vibrationDuration,
                                VibrationEffect.DEFAULT_AMPLITUDE
                            )
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(vibrationDuration)
                    }
                    launch {
                        vibrationStatus = "Bergetar"
                        delay(500L)
                        vibrationStatus = "Idle"
                    }
                }
                delay(200L)
            }
        }

        // --- UI STRUCTURE ---
        Scaffold(
            topBar = { TopAppBar(title = { Text("Asisten Navigasi Tunanetra") }) },
            floatingActionButton = {
                FloatingActionButton(onClick = { isFeedbackUIVisible = !isFeedbackUIVisible }) {
                    Icon(
                        imageVector = if (isFeedbackUIVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = "Toggle Feedback UI"
                    )
                }
            }
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                when {
                    modelState.isLoading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(); Spacer(Modifier.height(8.dp)); Text("Memuat Model AI...")
                    }

                    modelState.error != null -> Text(
                        "Error: ${modelState.error}",
                        textAlign = TextAlign.Center
                    )

                    cameraPermission.status.isGranted -> {
                        KameraUI(
                            modifier = Modifier.fillMaxSize(),
                            session = modelState.session,
                            env = modelState.env,
                            result = analysisResult,
                            ttsStatus = ttsStatus,
                            vibrationStatus = vibrationStatus,
                            depthMapAlpha = depthMapAlpha,
                            isFeedbackUIVisible = isFeedbackUIVisible,
                            onAlphaChange = { depthMapAlpha = it },

                            // --- CORE STABILIZATION LOGIC ---
                            onAnalyzed = { newResult ->
                                val rawDistance = newResult.distanceInMeters

                                // Langkah 1: Smoothing
                                val smoothedInput = if (previousSmoothedDistance == 0f) {
                                    rawDistance
                                } else {
                                    (SMOOTHING_FACTOR * rawDistance) + ((1 - SMOOTHING_FACTOR) * previousSmoothedDistance)
                                }
                                previousSmoothedDistance = smoothedInput

                                // Langkah 2: Safety Bias Decision Logic
                                val currentStable = stableDistance
                                val now = System.currentTimeMillis()


                                val finalDistance = when {
                                    // Kondisi A: Inisialisasi awal
                                    currentStable == null -> {
                                        lastResetTime = now
                                        smoothedInput
                                    }

                                    // Kondisi B: Reset Periodik (Soft Reset) setiap 30 detik
                                    (now - lastResetTime) > RESET_INTERVAL -> {
                                        lastResetTime = now
                                        Log.d("StabilityLogic", "RESET: Kalibrasi ulang timer 30 detik")
                                        smoothedInput
                                    }

                                    // Kondisi C: Perubahan Kecil (<= 0.25m) -> Terapkan Safety Hold
                                    abs(smoothedInput - currentStable) <= STABILITY_THRESHOLD -> {
                                        // Mengambil nilai minimum (terdekat) untuk keamanan
                                        minOf(smoothedInput, currentStable)
                                    }

                                    // Kondisi D: Perubahan Besar -> Update Instan
                                    else -> {
                                        smoothedInput
                                    }
                                }

                                // Memperbarui state jarak stabil
                                stableDistance = finalDistance

                                // Send STABLE distance to UI/Feedback
                                analysisResult = newResult.copy(distanceInMeters = finalDistance)
                            }
                        )
                    }

                    else -> PermissionRequestUI(cameraPermission.status.isPermanentlyDenied()) {
                        if (cameraPermission.status.isPermanentlyDenied()) {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            })
                        } else cameraPermission.launchPermissionRequest()
                    }
                }
            }
        }
    }


    @Composable
    fun FeedbackStatusUI(
        modifier: Modifier = Modifier,
        distance: Float,
        ttsStatus: String,
        vibrationStatus: String,
        analysisFPS: Int,
        inferenceTime: Long,
        sourceResolution: String, // <-- Ditambahkan kembali
        depthMapAlpha: Float,
        onAlphaChange: (Float) -> Unit
    ) {
        Card(modifier = modifier) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .animateContentSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Estimasi Jarak",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "%.1f m".format(distance),
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(12.dp))
                Divider()
                Spacer(Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = "TTS Status",
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Suara: $ttsStatus",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Vibration,
                            contentDescription = "Vibration Status",
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Getaran: $vibrationStatus",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                Text(
                    "Transparansi Overlay: ${(depthMapAlpha * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = depthMapAlpha,
                    onValueChange = onAlphaChange,
                    valueRange = 0f..1f
                )

                Divider(Modifier.padding(vertical = 8.dp))

                Text(
                    "Analisis FPS: $analysisFPS",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Inference: $inferenceTime ms",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Resolusi Input: $sourceResolution", // <-- Ditambahkan kembali
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    @Composable
    fun KameraUI(
        modifier: Modifier = Modifier,
        session: OrtSession?,
        env: OrtEnvironment?,
        result: AnalysisResult?,
        ttsStatus: String,
        vibrationStatus: String,
        depthMapAlpha: Float,
        isFeedbackUIVisible: Boolean, // Kita gunakan ini untuk toggle gambar overlay
        onAlphaChange: (Float) -> Unit,
        onAnalyzed: (AnalysisResult) -> Unit
    ) {
        val lifecycleOwner = LocalLifecycleOwner.current
        val totalFrameTimeMs = (result?.inferenceTime ?: 400L) + 100L
        val analysisFPS = (1000L / totalFrameTimeMs).toInt()

        val sourceRes = result?.sourceResolution ?: "N/A"
        val context = LocalContext.current // Untuk memuat gambar dari drawable

        Box(
            modifier = modifier
        ) {
            // LAYER 1: Kamera (Paling Bawah)
            CameraPreview(
                owner = lifecycleOwner,
                session = session,
                env = env,
                onAnalyzed = onAnalyzed,
                modifier = Modifier.fillMaxSize()
            )

            // LAYER 2: Depth Map Overlay (Di tengah)
            ResultDisplay(
                bitmap = result?.depthMap,
                alpha = depthMapAlpha,
                modifier = Modifier.fillMaxSize()
            )

            // LAYER 3: Overlay Visualisasi Jarak (GAMBAR ANDA)
            // Kita tampilkan jika isFeedbackUIVisible adalah true
            AnimatedVisibility(
    //            visible = isFeedbackUIVisible,
                visible = true,
                modifier = Modifier.align(Alignment.Center)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.overlay_distance_guide), // Nama file PNG Anda
                    contentDescription = "Distance Guide Overlay",
                    modifier = Modifier
                        .fillMaxSize(0.8f), // Sesuaikan ukuran sesuai kebutuhan
                    contentScale = ContentScale.Fit, // Sesuaikan skala gambar
                    alpha = 0.7f // Sesuaikan transparansi gambar overlay jika perlu
                )
            }


            // LAYER 4: Feedback UI (Paling Atas)
            AnimatedVisibility(
                visible = isFeedbackUIVisible,
                modifier = Modifier
                    .align(Alignment.TopCenter)
            ) {
                FeedbackStatusUI(
                    distance = result?.distanceInMeters ?: 0f,
                    ttsStatus = ttsStatus,
                    vibrationStatus = vibrationStatus,
                    analysisFPS = analysisFPS,
                    inferenceTime = result?.inferenceTime ?: 0L,
                    sourceResolution = sourceRes,
                    depthMapAlpha = depthMapAlpha,
                    onAlphaChange = onAlphaChange,
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(0.9f)
                )
            }
        }
    }


    // --- VERSI CEPAT (Optimized) ---
    @Composable
    fun CameraPreview(
        owner: androidx.lifecycle.LifecycleOwner,
        session: OrtSession?,
        env: OrtEnvironment?,
        onAnalyzed: (AnalysisResult) -> Unit,
        modifier: Modifier = Modifier
    ) {
        val context = LocalContext.current;
        val providerFuture = remember { ProcessCameraProvider.getInstance(context) };
        AndroidView(
            factory = {
                PreviewView(it).also { previewView ->
                    previewView.scaleType = PreviewView.ScaleType.FILL_CENTER

                    providerFuture.addListener({
                        try {
                            val provider = providerFuture.get();

                            // --- MINTA 640x480 (4:3) ---
                            val resolutionSelector = ResolutionSelector.Builder()
                                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        android.util.Size(640, 480),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                    )
                                )
                                .build()

                            val preview = Preview.Builder()
                                .setResolutionSelector(resolutionSelector)
                                .build()
                                .apply { setSurfaceProvider(previewView.surfaceProvider) };

                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(resolutionSelector)
                                .setTargetRotation(previewView.display.rotation)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build();

                            analysis.setAnalyzer(
                                Executors.newSingleThreadExecutor(),
                                DepthAnalyzer(session, env, onAnalyzed) // Panggil analyzer cepat
                            );
                            provider.unbindAll();
                            provider.bindToLifecycle(
                                owner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis
                            )
                        } catch (e: Exception) {
                            Log.e("CameraPreview", "Gagal bindToLifecycle: $e", e)
                        }
                    }, ContextCompat.getMainExecutor(it))
                }
            },
            modifier = modifier
        )
    }

    // (UI Baru)
    @Composable
    fun ResultDisplay(
        bitmap: Bitmap?,
        modifier: Modifier = Modifier,
        alpha: Float = 1.0f
    ) = Box(
        modifier = modifier.background(ComposeColor.Transparent),
        contentAlignment = Alignment.Center
    ) {
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "Hasil Peta Kedalaman",
                contentScale = ContentScale.FillBounds, // Stretch
                modifier = Modifier.fillMaxSize(),
                alpha = alpha
            )
        }
    }

    // (Tidak berubah)
    @Composable
    fun PermissionRequestUI(isPermanent: Boolean, onRequest: () -> Unit) = Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Default.CameraAlt,
            contentDescription = null,
            modifier = Modifier.size(48.dp)
        ); Spacer(Modifier.height(16.dp)); Text(
        if (isPermanent) "Izin kamera ditolak permanen. Aktifkan manual di pengaturan." else "Aplikasi membutuhkan izin kamera.",
        textAlign = TextAlign.Center
    ); Spacer(Modifier.height(16.dp)); Button(onClick = onRequest) { Text(if (isPermanent) "Buka Pengaturan" else "Beri Izin") }
    }

    // --- VERSI CEPAT (Optimized) ---
    private class DepthAnalyzer(
        private val session: OrtSession?,
        private val env: OrtEnvironment?,
        private val onResult: (AnalysisResult) -> Unit
    ) : ImageAnalysis.Analyzer {

        private val MODEL_WIDTH = 252
        private val MODEL_HEIGHT = 252

        @androidx.annotation.OptIn(ExperimentalGetImage::class)
        override fun analyze(image: ImageProxy) {
            if (session == null || env == null) {
                image.close(); return
            };

            // 1. Konversi ke Bitmap (cepat, 640x480-ish + cropRect)
            val sourceBmp = image.toBitmap() ?: run { image.close(); return };

            val resolutionStr = "${sourceBmp.width}x${sourceBmp.height}"

            var inferenceDuration = 0L;
            var ortResults: OrtSession.Result? = null;
            try {
                // 2. Tentukan dimensi sumber setelah rotasi
                val rotationDegrees = image.imageInfo.rotationDegrees.toFloat()
                val (srcWidth, srcHeight) = if (rotationDegrees == 90f || rotationDegrees == 270f) {
                    sourceBmp.height to sourceBmp.width
                } else {
                    sourceBmp.width to sourceBmp.height
                }

                // 3. Buat Matrix (Rotate + Scale)
                val matrix = Matrix().apply {
                    postTranslate(-sourceBmp.width / 2f, -sourceBmp.height / 2f)
                    postRotate(rotationDegrees)
                    val scaleX = MODEL_WIDTH.toFloat() / srcWidth
                    val scaleY = MODEL_HEIGHT.toFloat() / srcHeight
                    postScale(scaleX, scaleY)
                    postTranslate(MODEL_WIDTH / 2f, MODEL_HEIGHT / 2f)
                }

                // 4. Terapkan Matrix (cepat)
                val finalBitmap = Bitmap.createBitmap(
                    sourceBmp, 0, 0, sourceBmp.width, sourceBmp.height, matrix, true
                )

                // 5. Preprocessing (super cepat, hanya konversi buffer)
                val inputBuffer = preprocessBitmap(finalBitmap)

                val shape = longArrayOf(1, 3, MODEL_WIDTH.toLong(), MODEL_HEIGHT.toLong());
                val inputTensor = OnnxTensor.createTensor(
                    env,
                    inputBuffer,
                    shape
                );

                inputTensor.use {
                    inferenceDuration = measureTimeMillis {
                        // Ini akan jalan di CPU-Only, dan harusnya ~400ms
                        ortResults = session.run(mapOf(session.inputNames.first() to it))
                    }
                };

                ortResults?.use { results ->
                    val outputTensor = results.first().value as OnnxTensor;
                    val depthMap = convertTensorToBitmap(outputTensor);
                    val centerDepth = getAverageDepthInCenter(depthMap);
                    val distance = convertDepthValueToDistance(centerDepth);
                    onResult(
                        AnalysisResult(
                            depthMap,
                            inferenceDuration,
                            distance,
                            resolutionStr
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e("DepthAnalyzer", "Gagal inferensi", e)
            } finally {
                ortResults?.close();
                image.close()
                // Tidak ada Thread.sleep. Kita biarkan dia lari secepatnya.
            }
        }
    }
