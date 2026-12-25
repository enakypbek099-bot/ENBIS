package com.enbis.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/** Экран «Доступы» из enbis.html, привязанный к реальным разрешениям Android. */
class PermissionsView(
    private val activity: Activity,
    private val toast: (String) -> Unit,
    private val onCount: (String) -> Unit
) : LinearLayout(activity) {

    private class Item(val id: String, val name: String, val code: String)

    private val basic = listOf(
        Item("mic", "Микрофон", "Audio / Speech"),
        Item("clipboard", "Буфер обмена", "Clipboard API"),
        Item("notifications", "Уведомления", "Notification"),
        Item("geolocation", "Геолокация", "Geolocation"),
        Item("wakelock", "Не гасить экран", "WakeLock API")
    )

    private val system = listOf(
        Item("bg_mic", "Фоновый микрофон (Wake Word)", "ForegroundService"),
        Item("battery", "Работа в фоне без ограничений", "Battery Unrestricted"),
        Item("write_settings", "Яркость и авто-датчик", "WRITE_SETTINGS"),
        Item("media_session", "Управление плеерами", "MEDIA_SESSION"),
        Item("accessibility", "Экран и ввод текста", "AccessibilityService"),
        Item("overlay", "Поверх других окон", "SYSTEM_ALERT_WINDOW"),
        Item("routines", "Samsung Modes & Routines", "One UI 9"),
        Item("shizuku", "Расширенный режим", "Shizuku / ADB")
    )

    private val denied = mutableSetOf<String>()
    private var keepScreenOn = false
    private var previous: Map<String, Boolean>? = null

    init {
        orientation = VERTICAL
        refresh()
    }

    // ---------- Состояние ----------

    private fun has(permission: String) =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun basicOn(id: String): Boolean = when (id) {
        "mic" -> has(Manifest.permission.RECORD_AUDIO)
        "clipboard" -> true
        "notifications" -> has(Manifest.permission.POST_NOTIFICATIONS)
        "geolocation" -> has(Manifest.permission.ACCESS_COARSE_LOCATION)
        "wakelock" -> keepScreenOn
        else -> false
    }

    private fun systemOn(id: String): Boolean = when (id) {
        "bg_mic" -> EnbisListenerService.isRunning
        "battery" -> activity.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(activity.packageName)
        "write_settings" -> Settings.System.canWrite(activity)
        "media_session" -> true // команды активному плееру не требуют разрешения
        "accessibility" -> accessibilityOn()
        "overlay" -> Settings.canDrawOverlays(activity)
        else -> false // Routines и Shizuku: состояние не отслеживается
    }

    private fun accessibilityOn(): Boolean {
        val mine = ComponentName(activity, EnbisAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            activity.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == mine }
    }

    // ---------- Действия ----------

    private fun open(intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (e: SecurityException) {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun packageScreen(action: String) =
        Intent(action, Uri.parse("package:${activity.packageName}"))

    private fun openApp(packageName: String, fallback: String) {
        try {
            activity.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: ActivityNotFoundException) {
            open(Intent(fallback))
        } catch (e: SecurityException) {
            open(Intent(fallback))
        }
    }

    private fun request(id: String, code: Int, vararg permissions: String) {
        val blocked = id in denied &&
            permissions.none { activity.shouldShowRequestPermissionRationale(it) }
        if (blocked) open(packageScreen(Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
        else activity.requestPermissions(arrayOf(*permissions), code)
    }

    private fun tapBasic(id: String) {
        when {
            id == "clipboard" -> toast("Буфер обмена готов")
            id == "wakelock" -> setKeepScreenOn(!keepScreenOn)
            basicOn(id) -> open(packageScreen(Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
            id == "mic" -> request(id, REQ_MIC, Manifest.permission.RECORD_AUDIO)
            id == "notifications" ->
                request(id, REQ_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
            id == "geolocation" -> request(
                id, REQ_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
        refresh()
    }

    private fun tapSystem(id: String) {
        when (id) {
            "bg_mic" -> toggleService()
            "battery" -> open(
                if (systemOn(id)) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                else packageScreen(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            )
            "write_settings" -> open(packageScreen(Settings.ACTION_MANAGE_WRITE_SETTINGS))
            "media_session" -> toast("Разрешение не требуется")
            "accessibility" -> open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "overlay" -> open(packageScreen(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            "routines" -> openApp("com.samsung.android.app.routines", Settings.ACTION_SETTINGS)
            "shizuku" -> openApp(
                "moe.shizuku.privileged.api",
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            )
        }
    }

    private fun setKeepScreenOn(on: Boolean) {
        keepScreenOn = on
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) activity.window.addFlags(flag) else activity.window.clearFlags(flag)
        toast(if (on) "Экран удерживается активным" else "WakeLock выключен")
    }

    private fun toggleService() {
        val service = Intent(activity, EnbisListenerService::class.java)
        if (EnbisListenerService.isRunning) {
            activity.stopService(service)
        } else if (has(Manifest.permission.RECORD_AUDIO) &&
            has(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            activity.startForegroundService(service)
        } else {
            request(
                "bg_mic", REQ_SERVICE,
                Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS
            )
        }
        postDelayed({ refresh() }, 300)
    }

    private fun requestBasic() {
        if (!keepScreenOn) setKeepScreenOn(true)
        val missing = listOf(
            Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS
        ).filterNot { has(it) }
        if (missing.isNotEmpty()) {
            activity.requestPermissions(missing.toTypedArray(), REQ_BASIC)
        }
        refresh()
    }

    fun onPermissionResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code !in REQ_MIC..REQ_BASIC || results.isEmpty()) return
        val id = when (code) {
            REQ_MIC -> "mic"
            REQ_NOTIFICATIONS -> "notifications"
            REQ_LOCATION -> "geolocation"
            REQ_SERVICE -> "bg_mic"
            else -> null
        }
        if (id != null) {
            val granted = if (code == REQ_LOCATION) basicOn(id)
            else results.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) denied.remove(id) else denied.add(id)
        }
        permissions.forEachIndexed { i, permission ->
            if (results.getOrNull(i) != PackageManager.PERMISSION_GRANTED) {
                if (permission == Manifest.permission.RECORD_AUDIO) denied.add("mic")
                if (permission == Manifest.permission.POST_NOTIFICATIONS) {
                    denied.add("notifications")
                }
            }
        }
        // Сервис стартует при разрешённом микрофоне, даже если уведомления отклонены
        if (code == REQ_SERVICE && has(Manifest.permission.RECORD_AUDIO)) {
            activity.startForegroundService(Intent(activity, EnbisListenerService::class.java))
            postDelayed({ refresh() }, 300)
        }
        refresh()
    }

    // ---------- Отрисовка ----------

    fun refresh() {
        removeAllViews()
        val on = system.associate { it.id to systemOn(it.id) }
        previous?.let { old ->
            system.firstOrNull { old[it.id] != on[it.id] }?.let {
                toast(it.name + ": " + if (on[it.id] == true) "разрешено" else "отключено")
            }
        }
        previous = on

        val count = basic.count { basicOn(it.id) } + on.values.count { it }
        val total = basic.size + system.size
        onCount("$count/$total")

        val summary = row().apply {
            addView(
                text("$count / $total", 24f, TEXT, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)),
                LayoutParams(0, WRAP_CONTENT, 1f)
            )
            addView(button("Запросить базовые", 0x26FF5B1F, 0x5CFF5B1F, 0xFFFFD0A0.toInt()) {
                requestBasic()
            })
        }
        addPanel(listOf(summary))

        addPanel(
            listOf(header("Браузер (Web API)", "Live", OK, 0x1F2EE59D, 0x572EE59D)) +
                basic.map { item ->
                    val active = basicOn(item.id)
                    val label = when {
                        active -> "Активно"
                        item.id == "mic" && !activity.packageManager
                            .hasSystemFeature(PackageManager.FEATURE_MICROPHONE) -> "Недоступно"
                        item.id in denied -> "Запрещено"
                        else -> "Запросить"
                    }
                    val control = if (active) {
                        button(label, 0x0AFFFFFF, 0x1AFFFFFF, 0xFFA6B2C0.toInt()) {
                            tapBasic(item.id)
                        }
                    } else {
                        button(label, 0xE61C2026.toInt(), 0x24FFFFFF, TEXT) { tapBasic(item.id) }
                    }
                    card(item, active, control)
                },
            8f
        )

        addPanel(
            listOf(header("Android / Фон и система", "Мост", WARN, 0x1FFFB020, 0x47FFB020)) +
                system.map { item ->
                    val active = on[item.id] == true
                    val toggle = Toggle(activity, active).apply {
                        contentDescription = item.name
                        isClickable = true
                        setOnClickListener { tapSystem(item.id) }
                    }
                    card(item, active, toggle)
                },
            8f
        )
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun box(fill: Int, border: Int, radius: Float) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1f), border)
    }

    private fun text(value: String, size: Float, color: Int, face: Typeface) =
        TextView(activity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
            setTextColor(color)
            typeface = face
        }

    private fun button(
        label: String, fill: Int, border: Int, color: Int, action: () -> Unit
    ) = text(label, 12f, color, Typeface.create(Typeface.DEFAULT, 600, false)).apply {
        background = box(fill, border, 9f)
        setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        setOnClickListener { action() }
    }

    private fun header(
        title: String, pill: String, color: Int, fill: Int, border: Int
    ) = row().apply {
        val caption = text(title, 11f, MUTED, Typeface.DEFAULT_BOLD).apply {
            isAllCaps = true
            letterSpacing = 0.1f
        }
        addView(caption, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(
            text(pill, 10f, color, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).apply {
                isAllCaps = true
                letterSpacing = 0.06f
                background = box(fill, border, 99f)
                setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            }
        )
    }

    private fun card(item: Item, active: Boolean, control: View) = row().apply {
        background = if (active) box(0x0B2EE59D, 0x472EE59D, 12f)
        else box(0x06FFFFFF, 0x0FFFFFFF, 12f)
        setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
        val names = WrapRow(activity, dp(8f)).apply {
            addView(text(item.name, 14f, TEXT, Typeface.create(Typeface.DEFAULT, 600, false)))
            addView(text(item.code, 10f, MUTED, Typeface.MONOSPACE).apply {
                background = box(0x0FFFFFFF, Color.TRANSPARENT, 5f)
                setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            })
        }
        addView(names, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(control, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12f) })
    }

    private fun addPanel(children: List<View>, gap: Float = 12f) {
        val panel = LinearLayout(activity).apply {
            orientation = VERTICAL
            background = box(0xC70E1014.toInt(), 0x14FFFFFF, 16f)
            setPadding(dp(15f), dp(15f), dp(15f), dp(15f))
        }
        children.forEachIndexed { i, child ->
            panel.addView(child, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                // 12dp между заголовком и списком, затем gap между карточками
                topMargin = if (i == 0) 0 else dp(if (i == 1) 12f else gap)
            })
        }
        addView(panel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14f) })
    }

    /** Переключатель .switch 44×24. */
    private class Toggle(context: Context, private val on: Boolean) : View(context) {
        private val d = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((44 * d).toInt(), (24 * d).toInt())
        }

        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = if (on) 0x382EE59D else 0x14FFFFFF
            canvas.drawRoundRect(0f, 0f, 44 * d, 24 * d, 12 * d, 12 * d, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = d
            paint.color = if (on) 0x8C2EE59D.toInt() else 0x24FFFFFF
            canvas.drawRoundRect(d / 2, d / 2, 43.5f * d, 23.5f * d, 12 * d, 12 * d, paint)
            paint.style = Paint.Style.FILL
            paint.color = if (on) OK else 0xFF9FB0C4.toInt()
            canvas.drawCircle((if (on) 32f else 12f) * d, 12 * d, 9 * d, paint)
        }
    }

    /** Аналог flex-wrap для названия и кода разрешения. */
    private class WrapRow(context: Context, private val gap: Int) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = MeasureSpec.getSize(widthMeasureSpec)
            var x = 0
            var y = 0
            var line = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.measure(
                    MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                )
                if (x > 0 && x + child.measuredWidth > limit) {
                    x = 0
                    y += line + gap
                    line = 0
                }
                child.tag = x to y
                x += child.measuredWidth + gap
                line = max(line, child.measuredHeight)
            }
            setMeasuredDimension(limit, y + line)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                val (x, y) = child.tag as Pair<*, *>
                val left = x as Int
                val top = y as Int
                child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
            }
        }
    }

    private companion object {
        const val REQ_MIC = 10
        const val REQ_NOTIFICATIONS = 11
        const val REQ_LOCATION = 12
        const val REQ_SERVICE = 13
        const val REQ_BASIC = 14
        const val TEXT = 0xFFEEF4FA.toInt()
        const val MUTED = 0xFF7F8C9B.toInt()
        const val OK = 0xFF2EE59D.toInt()
        const val WARN = 0xFFFFB020.toInt()
    }
}
