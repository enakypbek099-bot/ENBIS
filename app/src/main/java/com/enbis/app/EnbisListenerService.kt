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
import android.net.Uri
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

/** Фоновый сервис microphone: слушает «ENBIS», отвечает как Jarvis и выполняет команды. */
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

    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            syncWithScreen()
            handler.postDelayed(this, 500)
        }
    }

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
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!hasMicrophone()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY

        EnbisVoice.init(this)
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

    private fun hasMicrophone() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun appVisible() = MainActivity.isScreenVisible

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
        val lang = EnbisVoice.getLanguage(this)
        try {
            val current = recognizer ?: createRecognizer().also { recognizer = it }
            current.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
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
                onDevice && languageError -> {
                    onDevice = false
                    release()
                    restart(300)
                }
                else -> {
                    if (languageError) {
                        val lang = EnbisVoice.getLanguage(this@EnbisListenerService)
                        show("Язык $lang недоступен")
                    }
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

    private fun handle(results: Bundle?) {
        val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim() ?: return
        val match = wakeWord.find(raw.lowercase()) ?: return
        val command = raw.substring(match.range.last + 1)
            .trim(' ', ',', '.', '!', '?', ':', '-', '—')
        if (command.isEmpty()) {
            val reply = EnbisVoice.wakeReply(this)
            show(reply)
            EnbisVoice.speak(this, reply)
            return
        }
        launchBlocked = false
        val status = EnbisCommandExecutor(commandContext).execute(command)
        val shown = if (launchBlocked) "Разрешите «Поверх других окон» в ENBIS" else status
        show(shown)
        EnbisVoice.speak(this, shown)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, EnbisListenerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            null,
            "Өшіру",
            stopPending
        ).build()

        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("ENBIS · ${EnbisVoice.langLabel(EnbisVoice.getLanguage(this))}")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(stopAction)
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
        const val ACTION_STOP = "com.enbis.app.ACTION_STOP"

        @Volatile
        var isRunning = false
            private set
    }
}

/** Служба специальных возможностей: мәтін жазу, батырма басу, Quick Settings, force-stop. */
class EnbisAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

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
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** Клавиатура болса да, болмаса да белсенді өріске (браузер/WebView/APK) мәтін жазады. */
    fun typeText(text: String, replaceAll: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false

        if (field.isPassword) return false

        val newText = if (replaceAll) {
            text
        } else {
            val old = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
            val from = field.textSelectionStart.takeIf { it in 0..old.length } ?: old.length
            val to = field.textSelectionEnd.takeIf { it in from..old.length } ?: from
            old.substring(0, from) + text + old.substring(to)
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true

        // Fallback: Clipboard арқылы ACTION_PASTE
        return field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    fun pasteClipboard(fallback: String?): Boolean {
        val clip = try {
            getSystemService(ClipboardManager::class.java).primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString()
        } catch (e: SecurityException) {
            null
        }
        val text = clip ?: fallback ?: return false
        val field = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
        if (field.isPassword) return false
        return typeText(text, replaceAll = false)
    }

    /** Экрандағы кез келген батырманы KZ/RU/EN атауы немесе транслитерация бойынша басады. */
    fun clickButtonByLabel(candidates: Set<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val match = findClickableNode(root, candidates) ?: return false
        return performClickUp(match)
    }

    /** Жоғарғы панельді (Quick Settings) ашып, Wi-Fi/GPS/Bluetooth/Хотспот батырмасын басады. */
    fun toggleQuickSetting(aliases: Set<String>, desiredOn: Boolean? = null): Boolean {
        val opened = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        if (!opened) return false

        fun attempt(step: Int) {
            val root = rootInActiveWindow
            if (root != null) {
                val tile = findQuickTile(root, aliases)
                if (tile != null) {
                    val already = detectTileOn(tile)
                    if (desiredOn == null || already == null || already != desiredOn) {
                        performClickUp(tile)
                    }
                    handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 260)
                    return
                }
            }
            if (step < 5) {
                handler.postDelayed({ attempt(step + 1) }, 180)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
        handler.postDelayed({ attempt(0) }, 320)
        return true
    }

    /** Қолданбаны фоннан түбегейлі жабады (Shizuku-сыз, App Info -> Тоқтату -> ОК). */
    fun forceStopApp(packageName: String): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            return false
        }

        val stopWords = setOf("остановить", "тоқтату", "мәжбүрлі тоқтату", "force stop", "stop")
        val confirmWords = setOf("ок", "ok", "остановить", "тоқтату", "force stop", "да", "yes")

        fun tryClickStop(step: Int) {
            val root = rootInActiveWindow
            if (root != null) {
                val stopBtn = findClickableNode(root, stopWords)
                if (stopBtn != null && stopBtn.isEnabled) {
                    performClickUp(stopBtn)
                    handler.postDelayed({ tryClickConfirm(0) }, 260)
                    return
                }
            }
            if (step < 6) handler.postDelayed({ tryClickStop(step + 1) }, 180)
            else performGlobalAction(GLOBAL_ACTION_HOME)
        }

        fun tryClickConfirm(step: Int) {
            val root = rootInActiveWindow
            if (root != null) {
                val okBtn = findClickableNode(root, confirmWords)
                if (okBtn != null && okBtn.isEnabled) {
                    performClickUp(okBtn)
                    handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 220)
                    return
                }
            }
            if (step < 5) handler.postDelayed({ tryClickConfirm(step + 1) }, 180)
            else performGlobalAction(GLOBAL_ACTION_HOME)
        }

        handler.postDelayed({ tryClickStop(0) }, 340)
        return true
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun findQuickTile(node: AccessibilityNodeInfo?, aliases: Set<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = normalizeNode(node.text?.toString())
        val d = normalizeNode(node.contentDescription?.toString())
        val hit = aliases.any { key ->
            val k = normalizeNode(key)
            k.isNotEmpty() && (t == k || d == k || d.startsWith("$k ") || t.contains(k) || d.contains(k))
        }
        if (hit && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findQuickTile(node.getChild(i), aliases)?.let { return it }
        }
        return null
    }

    private fun detectTileOn(node: AccessibilityNodeInfo): Boolean? {
        if (node.isCheckable) return node.isChecked
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val state = (node.stateDescription?.toString() ?: "").lowercase()
        val combined = "$desc $state"
        return when {
            combined.contains("выкл") || combined.contains("өшір") || combined.contains("off") -> false
            combined.contains("вкл") || combined.contains("қосулы") || combined.contains("on") -> true
            else -> null
        }
    }

    private fun findClickableNode(
        node: AccessibilityNodeInfo?,
        candidates: Set<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = normalizeNode(node.text?.toString())
        val d = normalizeNode(node.contentDescription?.toString())
        val hitExact = candidates.any { c ->
            val k = normalizeNode(c)
            k.isNotEmpty() && (t == k || d == k)
        }
        if (hitExact && node.isVisibleToUser) return node

        for (i in 0 until node.childCount) {
            findClickableNode(node.getChild(i), candidates)?.let { return it }
        }

        val hitContains = candidates.any { c ->
            val k = normalizeNode(c)
            k.length >= 3 && (t.contains(k) || d.contains(k))
        }
        if (hitContains && node.isVisibleToUser) return node
        return null
    }

    private fun performClickUp(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
            hops++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun normalizeNode(value: String?): String =
        value?.lowercase()?.replace('ё', 'е')?.filter { it.isLetterOrDigit() } ?: ""

    companion object {
        @Volatile
        var instance: EnbisAccessibilityService? = null
            private set
    }
}
