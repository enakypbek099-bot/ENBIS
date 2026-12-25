package com.enbis.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.min

/**
 * Язык распознавания в фоне. Для казахского замените "ru-RU" на "kk-KZ".
 * Поддержка kk-KZ зависит от системного распознавателя речи на телефоне.
 */
private const val RECOGNITION_LANGUAGE = "ru-RU"

/** Фоновый сервис типа microphone: слушает слово активации и выполняет команды. */
class EnbisListenerService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val wakeWord = Regex("(enbis|энбис|енбис|энвис|енбіс)")
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var paused = true
    private var onDevice = false
    private var failures = 0
    private var shownText = ""
    private var launchBlocked = false

    private val again = Runnable { listen() }

    // Страховочная проверка на случай пропущенного уведомления от экрана
    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            syncWithScreen()
            handler.postDelayed(this, 500)
        }
    }

    // Запуск окон из сервиса: нужен NEW_TASK и право «Поверх других окон»
    private val commandContext by lazy {
        object : ContextWrapper(this@EnbisListenerService) {
            override fun startActivity(intent: Intent) {
                if (!Settings.canDrawOverlays(this@EnbisListenerService)) {
                    launchBlocked = true
                    throw SecurityException("Background activity launch is not allowed")
                }
                super.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasMicrophone()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "ENBIS", NotificationManager.IMPORTANCE_LOW)
        )
        shownText = "Фоновое прослушивание «ENBIS» включено"
        try {
            startForeground(
                NOTIFICATION_ID, notification(shownText),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        isRunning = true
        onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        MainActivity.onScreenChanged = ::syncWithScreen
        handler.post(watch)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        isRunning = false
        MainActivity.onScreenChanged = null
        handler.removeCallbacksAndMessages(null)
        release()
        super.onDestroy()
    }

    // ---------- Распознавание ----------

    private fun hasMicrophone() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun appVisible() = MainActivity.isScreenVisible

    /** Пока экран ENBIS открыт, микрофоном пользуется только MainActivity. */
    private fun syncWithScreen() {
        if (!active) return
        if (appVisible()) {
            if (!paused) {
                paused = true
                handler.removeCallbacks(again)
                release()
            }
        } else if (paused) {
            paused = false
            // Короткая пауза, чтобы система успела освободить микрофон экрана
            restart(300)
        }
    }

    private fun listen() {
        if (!active || paused) return
        if (!hasMicrophone()) {
            stopSelf()
            return
        }
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(this)) {
            show("Распознавание речи недоступно")
            restart(15_000)
            return
        }
        try {
            val current = recognizer ?: createRecognizer().also { recognizer = it }
            current.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, RECOGNITION_LANGUAGE)
            )
        } catch (e: RuntimeException) {
            retryWithBackoff()
        }
    }

    private fun createRecognizer(): SpeechRecognizer {
        val created = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        else SpeechRecognizer.createSpeechRecognizer(this)
        created.setRecognitionListener(listener)
        return created
    }

    private fun release() {
        val old = recognizer ?: return
        recognizer = null
        try {
            old.cancel()
            old.destroy()
        } catch (e: RuntimeException) {
            // Служба распознавания уже отключена
        }
    }

    private fun restart(delay: Long) {
        handler.removeCallbacks(again)
        if (active && !paused) handler.postDelayed(again, delay)
    }

    private fun retryWithBackoff() {
        release()
        failures++
        restart(min(failures * 1000L, 15_000L))
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            failures = 0
        }

        override fun onResults(results: Bundle?) {
            if (!active || paused) return
            handle(results)
            restart(300)
        }

        override fun onError(error: Int) {
            if (!active || paused) return
            val languageError = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
            when {
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    show("Нет доступа к микрофону")
                    stopSelf()
                }
                error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    failures = 0
                    restart(300)
                }
                // Нет офлайн-модели языка: переходим на обычный распознаватель
                onDevice && languageError -> {
                    onDevice = false
                    release()
                    restart(300)
                }
                else -> {
                    if (languageError) show("Язык $RECOGNITION_LANGUAGE недоступен")
                    retryWithBackoff()
                }
            }
        }

        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    // ---------- Команды ----------

    private fun handle(results: Bundle?) {
        val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim() ?: return
        val match = wakeWord.find(raw.lowercase()) ?: return
        val command = raw.substring(match.range.last + 1)
            .trim(' ', ',', '.', '!', '?', ':', '-', '—')
        if (command.isEmpty()) {
            show("Скажите имя и команду одной фразой")
            return
        }
        launchBlocked = false
        val status = EnbisCommandExecutor(commandContext).execute(command)
        show(if (launchBlocked) "Разрешите «Поверх других окон» в ENBIS" else status)
    }

    // ---------- Уведомление ----------

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("ENBIS")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun show(text: String) {
        if (text == shownText) return
        shownText = text
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val CHANNEL = "enbis_mic"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var isRunning = false
            private set
    }
}

/** Служба специальных возможностей: вставка текста и выход на главный экран. */
class EnbisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** Вставляет буфер обмена в активное поле; fallback нужен, если буфер не читается. */
    fun pasteClipboard(fallback: String?): Boolean {
        val field = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        if (!field.isEditable) return false
        if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true

        // Прямая установка заменяет всё поле, поэтому пароли не трогаем
        if (field.isPassword) return false
        val clip = try {
            getSystemService(ClipboardManager::class.java).primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString()
        } catch (e: SecurityException) {
            null
        }
        val addition = clip ?: fallback ?: return false

        // Сохраняем уже набранный текст и вставляем в позицию курсора
        val old = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val from = field.textSelectionStart.takeIf { it in 0..old.length } ?: old.length
        val to = field.textSelectionEnd.takeIf { it in from..old.length } ?: from
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                old.substring(0, from) + addition + old.substring(to)
            )
        }
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    /** Сворачивает текущее приложение на главный экран. */
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    companion object {
        /** Не null только пока система держит службу подключённой. */
        @Volatile
        var instance: EnbisAccessibilityService? = null
            private set
    }
}
