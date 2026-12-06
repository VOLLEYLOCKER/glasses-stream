package com.volleylocker.glassesstream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.SpecificDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Мінімальний застосунок: показує відео з камери окулярів Ray-Ban Meta на весь екран
 * (вертикально), екран не гасне. Далі TikTok LIVE транслює екран телефона.
 */
class MainActivity : ComponentActivity() {

    private lateinit var image: ImageView
    private lateinit var status: TextView
    private lateinit var panel: LinearLayout
    private lateinit var colorButton: Button

    private var streamJob: Job? = null
    private var permissionDeferred: CompletableDeferred<Unit>? = null

    // 0 = I420, 1 = NV12, 2 = NV21 (якщо кольори неправильні — перемикається кнопкою)
    private var yuvMode = 0
    private var frameCount = 0L

    private val permissionLauncher =
        registerForActivityResult(Wearables.RequestPermissionContract()) { _ ->
            permissionDeferred?.complete(Unit)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        buildUi()

        // Як в офіційному прикладі Meta: спочатку дозволи Bluetooth, потім initialize
        btLauncher.launch(
            arrayOf(
                android.Manifest.permission.BLUETOOTH,
                android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.INTERNET
            )
        )
    }

    private val btLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[android.Manifest.permission.BLUETOOTH_CONNECT] == false) {
            setStatus("Не дано дозвіл «Пристрої поблизу» (Bluetooth). Дозволь у налаштуваннях застосунку.")
        }
        initSdk()
    }

    private var sdkStarted = false

    private fun initSdk() {
        if (sdkStarted) return
        sdkStarted = true
        try {
            Wearables.initialize(this)
        } catch (e: Exception) {
            // уже ініціалізовано в цьому процесі — це нормально
        }

        // Метадані пристроїв оновлюються лише поки на них хтось підписаний
        lifecycleScope.launch {
            Wearables.devices.collect { ids ->
                ids.forEach { id ->
                    if (metaJobs[id] == null) {
                        metaJobs[id] = launch {
                            Wearables.devicesMetadata[id]?.collect { d -> meta[id] = d }
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            try {
                Wearables.registrationState.collect { state ->
                    setStatus("Реєстрація: $state")
                }
            } catch (e: Exception) {
                setStatus("Помилка стану реєстрації: $e")
            }
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                panel.visibility =
                    if (panel.visibility == android.view.View.VISIBLE) android.view.View.GONE
                    else android.view.View.VISIBLE
            }
        }
        root.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "Готово"
        }

        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            isAllCaps = false
            setOnClickListener { onClick() }
        }

        colorButton = btn("Кольори: I420 (натисни, якщо дивні)") {
            yuvMode = (yuvMode + 1) % 3
            colorButton.text = "Кольори: " + listOf("I420", "NV12", "NV21")[yuvMode]
        }

        qualityButton = btn("") { qualityIdx = (qualityIdx + 1) % qualities.size; refreshQuality() }
        fpsButton = btn("") { fpsIdx = (fpsIdx + 1) % fpsList.size; refreshQuality() }
        refreshQuality()

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            setPadding(24, 48, 24, 24)
            addView(status)
            addView(btn("1. Реєстрація в Meta AI") {
                try {
                    Wearables.startRegistration(this@MainActivity)
                } catch (e: Exception) {
                    setStatus("Помилка реєстрації: $e")
                }
            })
            addView(btn("2. Старт відео з окулярів") { startStream() })
            addView(qualityButton)
            addView(fpsButton)
            addView(btn("Якість: за замовчуванням (висока, 24 к/с)") {
                qualityIdx = 2; fpsIdx = 2; refreshQuality()
            })
            addView(colorButton)
            addView(btn("Стоп") { stopStream() })
            addView(TextView(this@MainActivity).apply {
                setTextColor(Color.LTGRAY)
                textSize = 12f
                text = "Торкнись картинки, щоб сховати/показати панель."
            })
        }
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        setContentView(root)
    }

    private lateinit var qualityButton: Button
    private lateinit var fpsButton: Button
    private val qualities = listOf(
        "низька 360x640" to VideoQuality.LOW,
        "середня 504x896" to VideoQuality.MEDIUM,
        "висока 720x1280" to VideoQuality.HIGH
    )
    private val fpsList = listOf(7, 15, 24, 30)
    private var qualityIdx = 2
    private var fpsIdx = 2

    private fun refreshQuality() {
        qualityButton.text = "Якість: ${qualities[qualityIdx].first}"
        fpsButton.text = "Кадри: ${fpsList[fpsIdx]} к/с"
    }

    private fun setStatus(text: String) {
        status.text = text
    }

    private var currentSession: com.meta.wearable.dat.core.session.DeviceSession? = null

    private fun closeSession() {
        try { currentSession?.stop() } catch (e: Throwable) { }
        currentSession = null
    }

    private fun stopStream() {
        streamJob?.cancel()
        streamJob = null
        closeSession()
        setStatus("Зупинено")
    }

    private val meta = java.util.concurrent.ConcurrentHashMap<com.meta.wearable.dat.core.types.DeviceIdentifier, com.meta.wearable.dat.core.types.Device>()
    private val metaJobs = java.util.concurrent.ConcurrentHashMap<com.meta.wearable.dat.core.types.DeviceIdentifier, Job>()

    private fun devInfo(): String {
        if (meta.isEmpty()) return "[немає пристроїв]"
        return meta.values.joinToString { d -> "${d.name}: link=${d.linkState}, compat=${d.compatibility}" }
    }

    private fun connectedId(): com.meta.wearable.dat.core.types.DeviceIdentifier? =
        meta.entries.firstOrNull { it.value.linkState == com.meta.wearable.dat.core.types.LinkState.CONNECTED }?.key

    private fun startStream() {
        streamJob?.cancel()
        closeSession()
        streamJob = lifecycleScope.launch {
            try {
                kotlinx.coroutines.delay(800)
                setStatus("Запит дозволу камери в Meta AI…")
                val deferred = CompletableDeferred<Unit>()
                permissionDeferred = deferred
                permissionLauncher.launch(Permission.CAMERA)
                deferred.await()

                setStatus("Створюю сесію з окулярами…")
                var tries = 0
                while (tries < 30 && connectedId() == null) {
                    setStatus("Чекаю окуляри… ${devInfo()}")
                    kotlinx.coroutines.delay(1000)
                    tries++
                }
                val created = Wearables.createSession(SpecificDeviceSelector(connectedId() ?: throw IllegalStateException("Окуляри не підключені (link). ${devInfo()}")))
                val session = created.getOrNull()
                    ?: throw IllegalStateException(
                        "createSession: ${created.errorOrNull()?.description}\nПристрої: ${devInfo()}"
                    )
                currentSession = session
                var lastErr = ""
                launch { session.state.collect { st -> setStatus("Сесія: $st $lastErr") } }
                launch {
                    session.errors.collect { er ->
                        lastErr = "| помилка: ${er.description}"
                        setStatus("Помилка сесії: ${er.description}")
                    }
                }
                session.start()
                val ok = kotlinx.coroutines.withTimeoutOrNull(30000) {
                    session.state.first { it == DeviceSessionState.STARTED }
                }
                if (ok == null) {
                    throw IllegalStateException("Сесія не стартувала за 30с. Стан: ${session.state.value} $lastErr")
                }

                setStatus("Запускаю камеру…")
                val config = StreamConfiguration(
                    videoQuality = qualities[qualityIdx].second,
                    frameRate = fpsList[fpsIdx]
                )
                val camera = session.addCamera(config).fold(
                    { it },
                    { error, _ -> throw IllegalStateException("addCamera: $error") }
                )
                val stream = camera.stream
                stream.start()

                setStatus("Чекаю на відео…")
                stream.videoStream.conflate().collect { frame -> showFrame(frame) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("Помилка: $e")
            }
        }
    }

    private suspend fun showFrame(frame: VideoFrame) {
        if (frame.isCompressed) {
            setStatus("Кадри стиснуті (HEVC): потрібен декодер. Напиши Claude.")
            return
        }
        val bmp = withContext(Dispatchers.Default) { yuvToBitmap(frame) } ?: return
        image.setImageBitmap(bmp)
        frameCount++
        if (frameCount % 60L == 1L) {
            setStatus("Відео йде: ${frame.width}x${frame.height}, кадрів: $frameCount")
        }
    }

    private fun yuvToBitmap(f: VideoFrame): Bitmap? {
        val w = f.width
        val h = f.height
        val ySize = w * h
        val cSize = ySize / 4
        val need = ySize + 2 * cSize
        val buf = f.buffer.duplicate()
        buf.rewind()
        if (buf.remaining() < need) return null

        val src = ByteArray(need)
        buf.get(src)
        val nv21 = ByteArray(need)
        System.arraycopy(src, 0, nv21, 0, ySize)

        when (yuvMode) {
            0 -> for (i in 0 until cSize) { // I420 (Y, U, V) -> NV21 (Y, VU)
                nv21[ySize + 2 * i] = src[ySize + cSize + i]
                nv21[ySize + 2 * i + 1] = src[ySize + i]
            }
            1 -> for (i in 0 until cSize) { // NV12 (Y, UV) -> NV21 (Y, VU)
                nv21[ySize + 2 * i] = src[ySize + 2 * i + 1]
                nv21[ySize + 2 * i + 1] = src[ySize + 2 * i]
            }
            else -> System.arraycopy(src, ySize, nv21, ySize, 2 * cSize) // NV21
        }

        val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, w, h), 85, out)
        val bytes = out.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    override fun onDestroy() {
        streamJob?.cancel()
        closeSession()
        super.onDestroy()
    }
}
