@file:Suppress("DEPRECATION")

package com.example.durakoutline

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.text.InputType
import android.widget.EditText
import java.io.ByteArrayOutputStream
import android.hardware.Camera
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * Живая камера с обводкой карт. На телефон ничего не записывается.
 * Если введён ключ Gemini, раз в 6 секунд один кадр отправляется в Google.
 */
class MainActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surface: SurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var status: TextView
    private var camera: Camera? = null
    private var ready = false
    private val detector = CardDetector()
    private var threshold = 170
    private lateinit var cfg: Config
    private var lastAi = 0L
    private var aiBusy = false
    private var aiText = ""
    private var tracks: List<CardBox> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cfg = Config(this)
        surface = SurfaceView(this)
        overlay = OverlayView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(32, 64, 32, 0) }
        val seek = SeekBar(this).apply {
            min = 100
            max = 240
            progress = threshold
            setPadding(64, 32, 64, 96)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { threshold = p }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        val root = FrameLayout(this)
        root.addView(surface, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(seek, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val keyField = EditText(this).apply {
            hint = "Ключ Gemini (пусто = без ИИ)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setBackgroundColor(0x99000000.toInt())
            setSingleLine()
            setText(cfg.apiKey)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    cfg.apiKey = s.toString().trim()
                    tracks = emptyList()
                    aiText = ""
                }
            })
        }
        root.addView(keyField, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = 180 })
        setContentView(root)
        surface.holder.addCallback(this)
        if (!allowed()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (allowed()) openCamera() else status.text = "Нет доступа к камере. Разрешите его в настройках приложения."
    }

    override fun surfaceCreated(holder: SurfaceHolder) { ready = true; openCamera() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { ready = false; closeCamera() }
    override fun onResume() { super.onResume(); openCamera() }
    override fun onPause() { closeCamera(); super.onPause() }

    private fun openCamera() {
        if (!ready || !allowed() || camera != null) return
        try {
            val cam = Camera.open() ?: throw RuntimeException("нет задней камеры")
            camera = cam
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(0, info)
            val p = cam.parameters
            val size = p.supportedPreviewSizes.minByOrNull { Math.abs(it.width - 1280) }!!
            p.setPreviewSize(size.width, size.height)
            if (p.supportedFocusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            cam.parameters = p
            cam.setDisplayOrientation(info.orientation)

            // Подгоняем окно под пропорции кадра, чтобы рамки совпадали с картинкой
            val root = surface.parent as FrameLayout
            val w = minOf(root.width, root.height * size.height / size.width)
            val lp = FrameLayout.LayoutParams(w, w * size.width / size.height, Gravity.CENTER)
            surface.layoutParams = lp
            overlay.layoutParams = FrameLayout.LayoutParams(lp)

            cam.setPreviewDisplay(surface.holder)
            var last = 0L
            cam.setPreviewCallback { data, _ ->
                val now = System.currentTimeMillis()
                // Рамки двигает сам телефон, ИИ только подписывает карты
                if (now - last >= 50) {
                    last = now
                    find(data, size.width, size.height, info.orientation)
                }
                if (cfg.apiKey.isNotEmpty() && !aiBusy && now - lastAi >= 6000) {
                    lastAi = now
                    ask(data.clone(), size.width, size.height, info.orientation)
                }
            }
            cam.startPreview()
        } catch (e: Exception) {
            status.text = "Камера не открылась: ${e.message}"
            closeCamera()
        }
    }

    /** Берёт яркость из кадра NV21, уменьшает вдвое, поворачивает и ищет карты. */
    private fun find(data: ByteArray, fw: Int, fh: Int, rotation: Int) {
        val w = fh / 2
        val h = fw / 2
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = if (rotation == 270) fw - 1 - y * 2 else y * 2
            val sy = if (rotation == 270) x * 2 else fh - 1 - x * 2
            val v = data[sy * fw + sx].toInt() and 255
            px[y * w + x] = (v shl 16) or (v shl 8) or v
        }
        val boxes = detector.detect(px, w, h, threshold, 8)
        val old = tracks
        tracks = boxes.map { box ->
            val prev = old.filter { distance(it, box) < 0.15f }.minByOrNull { distance(it, box) }
            if (prev == null) box else {
                // лёгкое сглаживание, чтобы рамка не дрожала
                fun mix(from: Float, to: Float) = from + (to - from) * 0.7f
                CardBox(mix(prev.x, box.x), mix(prev.y, box.y), mix(prev.w, box.w), mix(prev.h, box.h), prev.suit, prev.label)
            }
        }
        overlay.set(tracks, Color.GREEN, 3, false, "")
        status.text = "Карт в кадре: ${tracks.size}. $aiText"
    }

    /** Превращает кадр в повёрнутый JPEG в памяти и спрашивает Gemini. */
    private fun ask(data: ByteArray, w: Int, h: Int, rotation: Int) {
        aiBusy = true
        val key = cfg.apiKey
        Thread {
            val result = runCatching {
                val raw = ByteArrayOutputStream()
                YuvImage(data, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 80, raw)
                val bytes = raw.toByteArray()
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                val turn = Matrix().apply { postRotate(rotation.toFloat()) }
                val out = ByteArrayOutputStream()
                Bitmap.createBitmap(bmp, 0, 0, w, h, turn, true).compress(Bitmap.CompressFormat.JPEG, 80, out)
                GeminiClient.detect(key, out.toByteArray())
            }
            runOnUiThread {
                aiBusy = false
                if (key != cfg.apiKey) return@runOnUiThread
                result.onSuccess { cards ->
                    // Подписываем ближайшую рамку: за время ответа карта могла сдвинуться
                    tracks = tracks.map { box ->
                        val card = cards.filter { distance(it, box) < 0.25f }.minByOrNull { distance(it, box) }
                        if (card == null) box else box.copy(suit = card.suit, label = card.label)
                    }
                    aiText = "ИИ узнал: " + cards.joinToString { it.label }
                }.onFailure { aiText = "ИИ: ${it.message}" }
            }
        }.start()
    }

    /** Расстояние между центрами двух рамок в долях экрана. */
    private fun distance(a: CardBox, b: CardBox): Float =
        Math.hypot((a.x + a.w / 2 - b.x - b.w / 2).toDouble(), (a.y + a.h / 2 - b.y - b.h / 2).toDouble()).toFloat()

    private fun closeCamera() {
        camera?.apply { setPreviewCallback(null); stopPreview(); release() }
        camera = null
    }
}
