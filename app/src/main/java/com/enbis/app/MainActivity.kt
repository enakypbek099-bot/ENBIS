package com.enbis.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

class MainActivity : Activity() {

    private lateinit var core: EnbisCoreView
    private lateinit var brand: BrandView
    private lateinit var statusLabel: TextView
    private lateinit var statusText: TextView
    private lateinit var perms: PermissionsView
    private lateinit var toastView: TextView
    private val hideToast = Runnable {
        toastView.animate().alpha(0f).translationY(dp(16f).toFloat()).setDuration(200)
    }

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var announced = false
    private var woke = false
    private var onDevice = false
    private var failures = 0
    private val handler = Handler(Looper.getMainLooper())
    private val again = Runnable { if (listening) listen() }
    private val wakeWord = Regex("(enbis|энбис|енбис|энвис|енбіс)")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        setContentView(buildScreen())
        setStatus(EnbisCoreView.Mode.IDLE, "Ожидание", IDLE_TEXT)
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun column() = row().apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }

    private fun label(value: String, size: Float, color: Int, face: Typeface) =
        TextView(this).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
            setTextColor(color)
            typeface = face
            includeFontPadding = false
            gravity = Gravity.CENTER
        }

    private fun pill(colors: IntArray, border: Int) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).apply {
            cornerRadius = dp(99f).toFloat()
            setStroke(dp(1f), border)
        }

    private fun buildScreen(): View {
        val semiBold = Typeface.create(Typeface.DEFAULT, 600, false)

        // Переключатель «Ядро / Доступы»
        val coreTab = label("Ядро", 12f, 0xFFF3F6FA.toInt(), semiBold).apply {
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            background = pill(
                intArrayOf(0xB83A3F48.toInt(), 0xD61C1F25.toInt()), 0x24FFFFFF
            )
        }
        val badge = label("0/13", 10f, 0xFFCFD8E3.toInt(), Typeface.MONOSPACE).apply {
            setPadding(dp(6f), dp(1f), dp(6f), dp(1f))
            background = pill(intArrayOf(0x14FFFFFF, 0x14FFFFFF), Color.TRANSPARENT)
        }
        val permsTab = row().apply {
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            addView(label("Доступы", 12f, 0xFF7C8796.toInt(), semiBold))
            addView(badge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(6f)
            })
        }
        val tabs = row().apply {
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            background = pill(intArrayOf(0xAD121418.toInt(), 0xAD121418.toInt()), 0x17FFFFFF)
            addView(coreTab)
            addView(permsTab, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(3f)
            })
        }

        fun select(corePage: Boolean, main: View) {
            main.visibility = if (corePage) View.VISIBLE else View.GONE
            perms.visibility = if (corePage) View.GONE else View.VISIBLE
            val active = pill(intArrayOf(0xB83A3F48.toInt(), 0xD61C1F25.toInt()), 0x24FFFFFF)
            coreTab.background = if (corePage) active else null
            permsTab.background = if (corePage) null else active
            coreTab.setTextColor(if (corePage) 0xFFF3F6FA.toInt() else 0xFF7C8796.toInt())
            (permsTab.getChildAt(0) as TextView).setTextColor(
                if (corePage) 0xFF7C8796.toInt() else 0xFFF3F6FA.toInt()
            )
            if (!corePage) perms.refresh()
        }

        toastView = label("", 12f, 0xFFEEF4FA.toInt(), semiBold).apply {
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            background = pill(intArrayOf(0xF0101216.toInt(), 0xF0101216.toInt()), 0x24FFFFFF)
            maxLines = 1
            alpha = 0f
        }
        perms = PermissionsView(this, ::showToast) { badge.text = it }
        perms.visibility = View.GONE

        brand = BrandView(this)
        val topBar = row().apply {
            setPadding(dp(2f), dp(6f), dp(2f), dp(6f))
            addView(brand)
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(tabs)
        }

        // Ядро и статус
        core = EnbisCoreView(this).apply { setOnClickListener { toggleListening() } }
        statusLabel = label("", 11f, 0, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
            .apply {
                letterSpacing = 0.2f
                isAllCaps = true
            }
        statusText = label("", 13f, 0xFF7F8C9B.toInt(), Typeface.DEFAULT).apply {
            maxWidth = dp(340f)
            setLineSpacing(0f, 1.2f)
        }
        val status = column().apply {
            minimumHeight = dp(42f)
            addView(statusLabel)
            addView(statusText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(5f)
            })
        }
        val side = dp(min(410f, resources.configuration.screenWidthDp * 0.92f))
        val main = column().apply {
            setPadding(0, 0, 0, dp(28f))
            addView(core, LinearLayout.LayoutParams(side, side))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(14f)
            })
        }

        val screen = column().apply {
            setPadding(dp(16f), dp(16f), dp(16f), dp(28f))
            addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(main, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(perms, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        coreTab.setOnClickListener { select(true, main) }
        permsTab.setOnClickListener { select(false, main) }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(screen)
        }
        return FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(
                toastView,
                FrameLayout.LayoutParams(
                    WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = dp(20f) }
            )
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    private fun showToast(message: String) {
        // Во время первичного построения экрана уведомления не нужны
        if (!::toastView.isInitialized) return
        handler.removeCallbacks(hideToast)
        toastView.text = message
        toastView.translationY = dp(16f).toFloat()
        toastView.animate().alpha(1f).translationY(0f).setDuration(200)
        handler.postDelayed(hideToast, 2300)
    }

    override fun onResume() {
        super.onResume()
        // Сервис должен освободить микрофон до того, как им займётся экран
        setScreenVisible(true)
        perms.refresh()
    }

    private fun setStatus(mode: EnbisCoreView.Mode, title: String, text: String) {
        core.mode = mode
        brand.mode = mode
        statusLabel.text = title
        statusText.text = text
        statusLabel.setTextColor(
            when (mode) {
                EnbisCoreView.Mode.IDLE -> 0xCC00E5FF.toInt()
                EnbisCoreView.Mode.LISTENING -> 0xFFFFD24C.toInt()
                EnbisCoreView.Mode.TRIGGERED -> 0xFFFF5B1F.toInt()
                EnbisCoreView.Mode.ERROR -> 0xFFFF4D6D.toInt()
            }
        )
    }

    // ---------- Прослушивание слова активации ----------

    private fun toggleListening() {
        if (listening) {
            stopListening()
            setStatus(EnbisCoreView.Mode.IDLE, "Ожидание", IDLE_TEXT)
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_REQUEST)
        } else {
            startListening()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        perms.onPermissionResult(requestCode, permissions, grantResults)
        if (requestCode != MIC_REQUEST || grantResults.isEmpty()) return
        if (grantResults[0] == PackageManager.PERMISSION_GRANTED) startListening()
        else noMicrophone()
    }

    private fun noMicrophone() {
        stopListening()
        setStatus(
            EnbisCoreView.Mode.ERROR, "Нет доступа к микрофону",
            "Разрешите микрофон во вкладке «Доступы»."
        )
    }

    private fun startListening() {
        onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus(
                EnbisCoreView.Mode.ERROR, "Нет Speech API",
                "Распознавание речи недоступно на этом устройстве."
            )
            return
        }
        listening = true
        announced = false
        failures = 0
        createRecognizer()
        listen()
    }

    private fun stopListening() {
        listening = false
        handler.removeCallbacks(again)
        recognizer?.destroy()
        recognizer = null
    }

    private fun createRecognizer() {
        recognizer?.destroy()
        recognizer = (if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        else SpeechRecognizer.createSpeechRecognizer(this)).apply {
            setRecognitionListener(listener)
        }
    }

    private fun listen() {
        woke = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        recognizer?.startListening(intent)
    }

    private fun restart() {
        handler.removeCallbacks(again)
        handler.postDelayed(again, 250)
    }

    private fun check(results: Bundle?, isFinal: Boolean) {
        if (!listening) return
        val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim() ?: return
        val heard = raw.lowercase()
        val match = wakeWord.find(heard) ?: return

        // Реакция ядра на имя: один раз за фразу
        if (!woke) {
            woke = true
            chime(wake = true)
            setStatus(EnbisCoreView.Mode.TRIGGERED, "ENBIS активирован", "Услышал: «$heard»")
        }
        // Команда выполняется только по итоговому результату
        if (!isFinal) return
        val command = raw.substring(match.range.last + 1)
            .trim(' ', ',', '.', '!', '?', ':', '-', '—')
        val status = if (command.isEmpty()) "Скажите имя и команду одной фразой"
        else EnbisCommandExecutor(this).execute(command)
        setStatus(EnbisCoreView.Mode.TRIGGERED, "ENBIS активирован", status)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            failures = 0
            if (!listening || announced) return
            announced = true
            chime(wake = false)
            setStatus(
                EnbisCoreView.Mode.LISTENING, "Слушаю «ENBIS»",
                "Произнесите имя «ENBIS» или «Энбис», чтобы активировать ядро."
            )
        }

        override fun onPartialResults(partialResults: Bundle?) =
            check(partialResults, isFinal = false)

        override fun onResults(results: Bundle?) {
            check(results, isFinal = true)
            restart()
        }

        override fun onError(error: Int) {
            if (!listening) return
            when {
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> noMicrophone()
                error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restart()
                // Нет офлайн-модели русского языка: переходим на обычный распознаватель
                onDevice && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) -> {
                    onDevice = false
                    createRecognizer()
                    restart()
                }
                ++failures <= 5 -> {
                    createRecognizer()
                    restart()
                }
                else -> {
                    stopListening()
                    setStatus(
                        EnbisCoreView.Mode.ERROR, "Ошибка",
                        "Не удалось запустить микрофон"
                    )
                }
            }
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun chime(wake: Boolean) {
        val rate = 44100
        val from = if (wake) 520.0 else 420.0
        val to = if (wake) 880.0 else 620.0
        val ramp = if (wake) 0.11 else 0.08
        var phase = 0.0
        val pcm = ShortArray(rate / 5) { i ->
            val t = i.toDouble() / rate
            phase += 2 * PI * from * (to / from).pow(minOf(t / ramp, 1.0)) / rate
            val gain = 0.055 * (0.0001 / 0.055).pow(minOf(t / 0.18, 1.0))
            (sin(phase) * gain * Short.MAX_VALUE).toInt().toShort()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        handler.postDelayed({ track.release() }, 400)
    }

    override fun onStop() {
        super.onStop()
        if (listening) {
            stopListening()
            setStatus(EnbisCoreView.Mode.IDLE, "Ожидание", IDLE_TEXT)
        }
        // Микрофон экрана уже освобождён, теперь его может занять сервис
        setScreenVisible(false)
    }

    override fun onDestroy() {
        stopListening()
        super.onDestroy()
    }

    /** Объёмная эмблема ENBIS (.brand-3d), без точки. */
    private class BrandView(context: Context) : View(context) {
        var mode = EnbisCoreView.Mode.IDLE
            set(value) {
                field = value
                invalidate()
            }

        private val d = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 16f * d
            letterSpacing = 0.2f
            typeface = Typeface.create(Typeface.DEFAULT, 800, false)
        }

        init {
            rotationX = 8f
            cameraDistance = 420f * d
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = textPaint.measureText("ENBIS") + 29.6f * d
            setMeasuredDimension(w.toInt(), (32f * d).toInt())
        }

        private fun plate(c: Canvas, dy: Float, color: Int, blur: Float, glow: Int) {
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.setShadowLayer(blur * d, 0f, dy * d, glow)
            c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 13 * d, 13 * d, paint)
            paint.clearShadowLayer()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val glow = when (mode) {
                EnbisCoreView.Mode.LISTENING -> 0x42FFD24C
                EnbisCoreView.Mode.TRIGGERED -> 0x5CFF5B1F
                else -> 0x1FFF5B1F
            }
            // Внешняя тень, свечение и нижняя «толщина»
            plate(canvas, 10f, 0xFF0F1217.toInt(), 11f, 0xD9000000.toInt())
            plate(canvas, 0f, 0xFF0F1217.toInt(), 10f, glow)
            plate(canvas, 3f, 0xFF0F1217.toInt(), 0.1f, 0xF205070A.toInt())

            paint.color = -1
            paint.shader = LinearGradient(
                w * 0.3f, 0f, w * 0.7f, h,
                intArrayOf(0xF5262B34.toInt(), 0xFA0F1217.toInt(), 0xFC080A0E.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(0f, 0f, w, h, 13 * d, 13 * d, paint)

            // Рамка со светлым верхним и тёмным нижним краем
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = d
            val top = when (mode) {
                EnbisCoreView.Mode.LISTENING -> 0x59FFE696
                EnbisCoreView.Mode.TRIGGERED -> 0x6B00E5FF
                else -> 0x60FFFFFF
            }
            paint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(top, 0x24FFFFFF, 0x24FFFFFF, 0xB8000000.toInt()),
                floatArrayOf(0f, 0.2f, 0.75f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(d / 2, d / 2, w - d / 2, h - d / 2, 13 * d, 13 * d, paint)

            val baseline = h / 2 - (textPaint.ascent() + textPaint.descent()) / 2
            textPaint.shader = LinearGradient(
                0f, 8 * d, 0f, 24 * d,
                intArrayOf(Color.WHITE, 0xFFDCE4EE.toInt(), 0xFF8F9CAD.toInt()),
                floatArrayOf(0f, 0.48f, 1f), Shader.TileMode.CLAMP
            )
            textPaint.setShadowLayer(2 * d, 0f, 2 * d, 0xE6000000.toInt())
            canvas.drawText("ENBIS", 15.6f * d, baseline, textPaint)
        }
    }

    companion object {
        private const val MIC_REQUEST = 1
        private const val IDLE_TEXT = "Нажмите на ядро — скажите «ENBIS» для активации."

        /** true между onResume и onStop. */
        var isScreenVisible = false
            private set

        /** Подписка фонового сервиса на открытие и закрытие экрана. */
        var onScreenChanged: (() -> Unit)? = null

        private fun setScreenVisible(visible: Boolean) {
            isScreenVisible = visible
            onScreenChanged?.invoke()
        }
    }
}
