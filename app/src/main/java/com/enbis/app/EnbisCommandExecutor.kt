package com.enbis.app

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import kotlin.math.roundToInt

/** KZ / RU / EN командаларын шатастырмай, Shizuku-сыз және API-сіз орындайды. */
class EnbisCommandExecutor(private val context: Context) {

    fun execute(phrase: String): String = try {
        route(phrase.trim())
    } catch (e: SecurityException) {
        "Нет разрешения для этой команды"
    } catch (e: Exception) {
        "Не удалось выполнить команду"
    }

    private fun route(phrase: String): String {
        val text = phrase.lowercase()
        val words = text.split(SEPARATORS).filter { it.isNotEmpty() }
        val core = words.dropLastWhile { it in POLITE }

        // Тіл ауыстыру (KZ / RU / EN)
        if (text.hasAny("қазақша сөйле", "қазақ тілі", "говори по-казахски")) {
            EnbisVoice.setLanguage(context, "kk-KZ")
            return "Қазақ тілі қосылды"
        }
        if (text.hasAny("орысша сөйле", "орыс тілі", "говори по-русски")) {
            EnbisVoice.setLanguage(context, "ru-RU")
            return "Русский язык включён"
        }
        if (text.hasAny("ағылшынша сөйле", "speak english", "english mode")) {
            EnbisVoice.setLanguage(context, "en-US")
            return "English mode enabled"
        }

        // Хабарламаны оқу (NotificationListener)
        if (isReadNotification(text)) {
            return EnbisNotificationListener.recentSummary(3)
        }

        // Кез келген бетке (браузер / WhatsApp / іздеу) мәтін жазу
        TYPE_AND_WRITE.find(phrase)?.let { match ->
            val value = phrase.substring(match.range.last + 1).trim(' ', ',', ':', '-', '—')
            if (value.isNotEmpty()) return writeHere(value)
        }
        COPY.find(phrase)?.let { return copy(phrase.substring(it.range.last + 1)) }

        // Вставка (буферден)
        val edges = listOfNotNull(core.firstOrNull(), core.lastOrNull())
        if (edges.any { it in PASTE_WORDS }) return paste()

        // Кез келген батырманы басу: «плайды бас» -> «Play»
        extractClickTarget(core)?.let { target ->
            return clickUi(target)
        }

        // Бағдарламаны жабу / фоннан өшіру (force-stop)
        if (edges.any { it in CLOSE_WORDS }) {
            return closeApp(core)
        }

        // YouTube және Браузер іздеу
        val youtube = words.indexOfFirst { it.startsWithAny("ютуб", "ютюб", "youtube") }
        if (youtube >= 0) return search(words, youtube, youtube = true)
        val browser = words.indexOfFirst {
            it.startsWithAny("браузер", "гугл", "google", "хром", "chrome")
        }
        if (browser >= 0) return search(words, browser, youtube = false)

        // Қолданбаны атымен ашу
        val appName = appName(core)
        if (appName != null) openApp(appName)?.let { return it }

        val desiredOn = when {
            text.hasAny(*OFF) -> false
            text.hasAny(*ON) -> true
            else -> null
        }

        return when {
            // Точка доступа (Wi-Fi-дан бұрын тексеру)
            text.hasAny("хотспот", "хот спот", "hotspot", "точк", "нүкте", "раздач", "раздай", "модем") ->
                toggleTile(
                    HOTSPOT_TILES, desiredOn,
                    "Точка доступа", Settings.ACTION_WIRELESS_SETTINGS
                )
            text.hasAny("wi-fi", "wifi", "вайфай", "вай фай", "вай-фай") ->
                toggleTile(
                    WIFI_TILES, desiredOn,
                    "Wi-Fi", Settings.ACTION_WIFI_SETTINGS
                )
            text.hasAny("bluetooth", "блютуз", "блютус") ->
                toggleTile(
                    BLUETOOTH_TILES, desiredOn,
                    "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS
                )
            text.hasAny("gps", "жпс", "геолокац", "орналасу", "локац", "location") ->
                toggleTile(
                    GPS_TILES, desiredOn,
                    "GPS", Settings.ACTION_LOCATION_SOURCE_SETTINGS
                )
            text.hasAny("мобильді интернет", "мобильные данные", "деректер", "мобильді деректер", "mobile data") ->
                toggleTile(
                    MOBILE_DATA_TILES, desiredOn,
                    "Мобильді интернет", Settings.ACTION_DATA_ROAMING_SETTINGS
                )
            text.hasAny("ұшақ", "самолёт", "самолет", "авиарежим", "airplane") ->
                toggleTile(
                    AIRPLANE_TILES, desiredOn,
                    "Ұшақ режимі", Settings.ACTION_AIRPLANE_MODE_SETTINGS
                )
            text.hasAny("автоповорот", "айналдыру", "rotation", "поворот экрана") ->
                toggleTile(
                    ROTATION_TILES, desiredOn,
                    "Автоайналдыру", Settings.ACTION_DISPLAY_SETTINGS
                )
            text.hasAny("не беспокоить", "мазалама", "dnd", "do not disturb") ->
                toggleTile(
                    DND_TILES, desiredOn,
                    "Мазаламау режимі", Settings.ACTION_SETTINGS
                )
            text.contains("таймер") || text.contains("timer") -> timer(numbers(words))
            text.contains("фонар") || text.contains("flashlight") ||
                words.any { it in setOf("шам", "шамды", "қолшам", "қолшамды") } -> torch(text)
            text.hasAny(
                "яркост", "ярче", "жарық", "автожарық", "автодатчик", "авто датчик",
                "авто-датчик", "brightness"
            ) -> brightness(text, numbers(words))
            else -> music(words)
                ?: if (appName != null) "Қолданба «$appName» табылмады"
                else "Түсінбедім, қайталап айтыңыз"
        }
    }

    // ---------- Мәтін жазу (Браузер / кез келген өріс) ----------

    private fun writeHere(value: String): String {
        val clean = value.trim()
        if (clean.isEmpty()) return "Жазатын мәтін жоқ"
        // Буферге де сақтаймыз (резерв ретінде)
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ENBIS", clean))
        lastCopied = clean

        val service = EnbisAccessibilityService.instance
            ?: return "Мәтін көшірілді. Тікелей жазу үшін Спец. возможности қосыңыз"
        return if (service.typeText(clean)) "Жазылды: $clean"
        else "Өріс табылмады, бірақ буферге көшірілді"
    }

    private fun copy(value: String): String {
        val clean = value.trim(' ', ',', ':', '-', '—')
        if (clean.isEmpty()) return "Көшіретін мәтін жоқ"
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ENBIS", clean))
        lastCopied = clean
        return "Буферге көшірілді"
    }

    private fun paste(): String {
        val service = EnbisAccessibilityService.instance
            ?: return "Спец. возможности қосылмаған"
        return if (service.pasteClipboard(lastCopied)) "Мәтін қойылды"
        else "Жазатын өрісті таңдаңыз"
    }

    // ---------- Батырма басу: «плайды бас» -> «Play» ----------

    private fun extractClickTarget(words: List<String>): String? {
        if (words.isEmpty()) return null
        val list = when {
            words.last() in CLICK_LAST -> words.dropLast(1)
            words.first() in CLICK_FIRST -> words.drop(1)
            else -> return null
        }
        return list.filterNot { it in APP_FILLER }.joinToString(" ").trim().ifEmpty { null }
    }

    private fun clickUi(rawTarget: String): String {
        val service = EnbisAccessibilityService.instance
            ?: return "Спец. возможности қосылмаған"

        val candidates = buildButtonCandidates(rawTarget)
        return if (service.clickButtonByLabel(candidates)) "Басылды: $rawTarget"
        else "«$rawTarget» батырмасы экраннан табылмады"
    }

    private fun buildButtonCandidates(raw: String): Set<String> {
        val set = mutableSetOf<String>()
        val clean = raw.lowercase().trim()
        val norm = normalize(clean)
        set.add(clean)
        set.add(norm)

        // Қазақша жалғауларды алып тастау: «плайды» -> «плай»
        val stripped = stripKazakhSuffix(norm)
        if (stripped.isNotEmpty()) {
            set.add(stripped)
            BUTTON_ALIASES[stripped]?.let { set.addAll(it) }
            set.add(translitRuToEn(stripped))
        }
        BUTTON_ALIASES[norm]?.let { set.addAll(it) }
        set.add(translitRuToEn(norm))
        return set.filter { it.isNotBlank() }.toSet()
    }

    // ---------- Бағдарламаны ашу / фоннан жабу (force-stop) ----------

    private fun closeApp(core: List<String>): String {
        val service = EnbisAccessibilityService.instance
            ?: return "Спец. возможности қосылмаған"

        val targetWords = core.filterNot { it in CLOSE_WORDS || it in APP_FILLER }
        if (targetWords.isEmpty()) {
            return if (service.goHome()) "Басты экранға шығарылды"
            else "Жинау мүмкін болмады"
        }

        val name = targetWords.joinToString(" ")
        val pkg = findBestApp(name)?.second?.packageName
        if (pkg != null && service.forceStopApp(pkg)) {
            return "Жабылуда: $name"
        }
        return if (service.goHome()) "Басты экранға шығарылды"
        else "«$name» табылмады"
    }

    private fun appName(words: List<String>): String? {
        val name = when {
            words.firstOrNull() in OPEN_FIRST -> words.drop(1)
            words.lastOrNull() in OPEN_LAST -> words.dropLast(1)
            else -> return null
        }
        return name.filterNot { it in APP_FILLER }.joinToString(" ").ifEmpty { null }
    }

    private fun findBestApp(name: String): Pair<String, android.content.pm.ActivityInfo>? {
        val manager = context.packageManager
        val apps = manager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PackageManager.ResolveInfoFlags.of(0)
        )

        val spoken = normalize(name)
        val stripped = stripKazakhSuffix(spoken)
        val stemmed = stem(name)
        val variants = mutableSetOf(spoken, stripped, stemmed, translitRuToEn(stripped))

        APP_ALIASES.forEach { (ru, lat) ->
            if (variants.any { it == stem(ru) || it == ru }) variants.add(lat)
        }
        variants.remove("")

        fun score(label: String): Int? {
            val full = normalize(label)
            return when {
                full == spoken || full == stripped -> 0
                full in variants || stem(label) in variants -> 1
                variants.any { it.length >= 4 && full.startsWith(it) } -> 2
                label.split(SEPARATORS).any { normalize(it) in variants } -> 3
                else -> null
            }
        }

        val best = apps.mapNotNull { info ->
            val label = info.loadLabel(manager).toString()
            score(label)?.let { Triple(it, label, info.activityInfo) }
        }.minWithOrNull(compareBy({ it.first }, { it.second.length })) ?: return null

        return best.second to best.third
    }

    private fun openApp(name: String): String? {
        val (label, activity) = findBestApp(name) ?: return null
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(activity.packageName, activity.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return if (launch(intent)) "Ашылды: $label" else "Ашу мүмкін болмады: $label"
    }

    // ---------- Quick Settings (Shizuku-сыз, root-сыз) ----------

    private fun toggleTile(
        aliases: Set<String>,
        desiredOn: Boolean?,
        label: String,
        fallbackAction: String
    ): String {
        val service = EnbisAccessibilityService.instance
        if (service != null && service.toggleQuickSetting(aliases, desiredOn)) {
            return when (desiredOn) {
                true -> "$label қосылды"
                false -> "$label өшірілді"
                null -> "$label ауыстырылды"
            }
        }
        val opened = launch(Intent(fallbackAction))
        return if (opened) "Баптау ашылды: $label"
        else "Спец. возможности қосылмаған"
    }

    // ---------- YouTube және браузер ----------

    private fun search(words: List<String>, platform: Int, youtube: Boolean): String {
        fun trimFiller(list: List<String>) =
            list.dropWhile { it in LEADING }.dropLastWhile { it in TRAILING }

        val query = trimFiller(words.drop(platform + 1))
            .ifEmpty { trimFiller(words.take(platform)) }
            .joinToString(" ")
        val encoded = Uri.encode(query)

        val opened = if (youtube) {
            val address = if (query.isEmpty()) "https://www.youtube.com"
            else "https://www.youtube.com/results?search_query=$encoded"
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(address))
            launch(Intent(view).setPackage("com.google.android.youtube")) || launch(view)
        } else {
            val address = if (query.isEmpty()) "https://www.google.com"
            else "https://www.google.com/search?q=$encoded"
            launch(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
        }
        val name = if (youtube) "YouTube" else "Браузер"
        return when {
            !opened -> "$name ашылмады"
            query.isEmpty() -> "Ашылды: $name"
            else -> "$name: $query"
        }
    }

    // ---------- Хабарлама ----------

    private fun isReadNotification(text: String): Boolean = text.hasAny(
        "хабарламаны оқы", "хабарлама оқы", "сообщение оқы", "смс оқы",
        "прочитай уведомлен", "прочитай сообщен", "что написали",
        "read notification", "read message"
    )

    // ---------- Таймер ----------

    private fun timer(words: List<String>): String {
        var seconds = 0L
        words.forEachIndexed { i, word ->
            val previous = words.getOrNull(i - 1)
            val unit = when {
                word.startsWith("полчаса") -> 1800L
                word.startsWithAny("час", "сағат", "hour") -> 3600L
                word.startsWithAny("мин", "min") -> 60L
                word.startsWithAny("сек", "sec") -> 1L
                else -> return@forEachIndexed
            }
            seconds += when {
                word.startsWith("полчаса") -> unit
                previous == "жарты" || previous == "пол" || previous == "half" -> unit / 2
                else -> (previous?.toLongOrNull() ?: 1L) * unit
            }
        }
        if (seconds == 0L) {
            seconds = (words.firstNotNullOfOrNull { it.toLongOrNull() } ?: 0L) * 60
        }
        if (seconds !in 1L..86400L) return "Таймер уақытын 24 сағатқа дейін айтыңыз"

        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds.toInt())
            .putExtra(AlarmClock.EXTRA_MESSAGE, "ENBIS")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return try {
            context.startActivity(intent)
            "Таймер: " + duration(seconds)
        } catch (e: ActivityNotFoundException) {
            "Сағат қолданбасы табылмады"
        } catch (e: SecurityException) {
            "SET_ALARM рұқсаты жоқ"
        }
    }

    private fun duration(total: Long): String = listOf(
        total / 3600 to "сағ", total % 3600 / 60 to "мин", total % 60 to "с"
    ).filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }

    // ---------- Фонарик ----------

    private fun torch(text: String): String {
        val on = !text.hasAny(*OFF)
        val camera = context.getSystemService(CameraManager::class.java)
        val id = camera.cameraIdList.firstOrNull {
            val info = camera.getCameraCharacteristics(it)
            info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                info.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: return "Фонарик табылмады"
        camera.setTorchMode(id, on)
        return if (on) "Фонарик қосылды" else "Фонарик өшірілді"
    }

    // ---------- Яркость ----------

    private fun brightness(text: String, words: List<String>): String {
        if (!Settings.System.canWrite(context)) return "WRITE_SETTINGS рұқсатын қосыңыз"
        val resolver = context.contentResolver

        fun setMode(mode: Int) =
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)

        if (text.hasAny("авто", "датчик", "auto")) {
            val off = text.hasAny(*OFF)
            setMode(
                if (off) Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                else Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            )
            return if (off) "Автожарық өшірілді" else "Автожарық қосылды"
        }

        val number = words.firstNotNullOfOrNull { it.toIntOrNull() }
        val down = text.hasAny("уменьш", "убав", "пониз", "темнее", "азайт", "төмендет", "lower", "dim")
        val up = text.hasAny("увелич", "прибав", "повыс", "добав", "ярче", "көбейт", "көбит", "жоғарылат", "raise", "brighter")
        val exact = number != null && ("до" in words || "дейін" in words || "қыл" in words || "to" in words)
        val current = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128) * 100f / 255f

        val percent = when {
            text.hasAny("максим", "толық", "max") -> 100
            text.hasAny("миним", "аз", "min") -> 1
            exact -> number!!
            down -> (current - (number ?: 10)).roundToInt()
            up -> (current + (number ?: 10)).roundToInt()
            number != null -> number
            else -> return "Жарықты пайызбен айтыңыз"
        }.coerceIn(1, 100)

        setMode(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(
            resolver, Settings.System.SCREEN_BRIGHTNESS,
            (percent * 255f / 100f).roundToInt()
        )
        return "Жарық $percent%"
    }

    // ---------- Музыка (өлең, алға, артқа, пауза) ----------

    private fun music(words: List<String>): String? {
        fun has(vararg stems: String) = words.any { it.startsWithAny(*stems) }
        val musicWord = words.any { it in MUSIC_WORDS }

        return when {
            has("следующ", "келесі", "дальше", "алға", "next", "skip") ->
                key(KeyEvent.KEYCODE_MEDIA_NEXT, "Келесі өлең")
            has("предыдущ", "алдыңғы", "артқа", "prev", "previous", "back") ->
                key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Алдыңғы өлең")
            has("пауз", "кідірт", "тоқтат", "останови", "стоп", "pause", "stop") ||
                (musicWord && has(*OFF)) ->
                key(KeyEvent.KEYCODE_MEDIA_PAUSE, "Пауза")
            has("продолж", "жалғастыр", "возобнов", "resume") ->
                key(KeyEvent.KEYCODE_MEDIA_PLAY, "Жалғастырылды")
            musicWord || has("сыграй", "ойнат", "play") -> {
                val title = words.filterNot { it in PLAY_FILLER || it in MUSIC_WORDS }
                    .joinToString(" ")
                if (title.isEmpty()) key(KeyEvent.KEYCODE_MEDIA_PLAY, "Өлең қосылды")
                else playSearch(title)
            }
            else -> null
        }
    }

    private fun key(code: Int, status: String): String {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return status
    }

    private fun playSearch(title: String): String {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .putExtra(SearchManager.QUERY, title)
        return if (launch(intent)) "Іздеу: $title" else "Музыка ойнатқыш табылмады"
    }

    // ---------- Жалпы көмекшілер ----------

    private fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    private fun normalize(value: String) =
        value.lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }

    private fun stripKazakhSuffix(word: String): String {
        if (word.length <= 3) return word
        for (end in KAZAKH_ENDINGS) {
            if (word.endsWith(end) && word.length - end.length >= 2) {
                return word.dropLast(end.length)
            }
        }
        return word
    }

    private fun stem(value: String) = value.split(SEPARATORS).joinToString("") {
        val word = normalize(it)
        if (word.length >= 4) word.trimEnd('а', 'я', 'у', 'ю', 'ы', 'и') else word
    }

    private fun translitRuToEn(input: String): String {
        val map = mapOf(
            'а' to "a", 'ә' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'ғ' to "g",
            'д' to "d", 'е' to "e", 'ё' to "e", 'ж' to "zh", 'з' to "z", 'и' to "i",
            'й' to "y", 'к' to "k", 'қ' to "k", 'л' to "l", 'м' to "m", 'н' to "n",
            'ң' to "n", 'о' to "o", 'ө' to "o", 'п' to "p", 'р' to "r", 'с' to "s",
            'т' to "t", 'у' to "u", 'ұ' to "u", 'ү' to "u", 'ф' to "f", 'х' to "h",
            'һ' to "h", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "sh", 'ы' to "y",
            'і' to "i", 'э' to "e", 'ю' to "yu", 'я' to "ya", 'ь' to "", 'ъ' to ""
        )
        return buildString {
            for (ch in input) append(map[ch] ?: ch.toString())
        }
    }

    private fun numbers(words: List<String>): List<String> {
        val result = mutableListOf<String>()
        var sum: Int? = null
        for (word in words) {
            val value = NUMBERS[word]
            val total = sum
            if (value != null && total != null &&
                ((value < 10 && total >= 20 && total % 10 == 0) ||
                    (value < 10 && total == 10) ||
                    (value < 100 && total == 100))
            ) {
                sum = total + value
                continue
            }
            if (total != null) result.add(total.toString())
            sum = value
            if (value == null) result.add(word)
        }
        sum?.let { result.add(it.toString()) }
        return result
    }

    private fun String.hasAny(vararg parts: String) = parts.any { contains(it) }
    private fun String.startsWithAny(vararg parts: String) = parts.any { startsWith(it) }

    private companion object {
        @Volatile
        var lastCopied: String? = null

        val POLITE = setOf("ет", "бер", "пожалуйста", "please", "шы", "ші")
        val PASTE_WORDS = setOf("вставь", "вставить", "выставит", "қой", "жабыстыр", "paste")
        val CLOSE_WORDS = setOf("закрой", "закрыть", "жап", "жапшы", "жабу", "close", "kill", "сөндір")
        val OPEN_FIRST = setOf("открой", "открыть", "запусти", "open", "launch")
        val OPEN_LAST = setOf("аш", "ашшы", "ашу", "ашып")
        val CLICK_FIRST = setOf("нажми", "нажать", "кликни", "click", "press", "tap")
        val CLICK_LAST = setOf("бас", "басшы", "басу")

        val APP_FILLER = setOf(
            "приложение", "программу", "қосымша", "қосымшаны", "қосымшасын",
            "кнопку", "батырма", "батырмасын", "button",
            "мне", "маған", "пожалуйста", "please", "на", "в", "the"
        )
        val KAZAKH_ENDINGS = listOf("ды", "ді", "ты", "ті", "ны", "ні", "ға", "ге", "қа", "ке", "да", "де", "та", "те")

        val ON = arrayOf("включ", "қос", "жақ", "enable", "turn on", "start")
        val OFF = arrayOf("выключ", "отключ", "погаси", "өшір", "сөндір", "disable", "turn off")

        val APP_ALIASES = mapOf(
            "телеграм" to "telegram", "телеграмм" to "telegram",
            "ватсап" to "whatsapp", "вотсап" to "whatsapp", "вацап" to "whatsapp",
            "инстаграм" to "instagram", "тикток" to "tiktok", "тик ток" to "tiktok",
            "спотифай" to "spotify", "вайбер" to "viber", "зум" to "zoom",
            "нетфликс" to "netflix", "фейсбук" to "facebook", "ютуб" to "youtube"
        )

        val BUTTON_ALIASES = mapOf(
            "плай" to setOf("play", "воспроизвести", "ойнату"),
            "плей" to setOf("play", "воспроизвести", "ойнату"),
            "play" to setOf("play", "плай", "плей", "воспроизвести", "ойнату"),
            "пауза" to setOf("pause", "пауза", "кідірту"),
            "стоп" to setOf("stop", "остановить", "тоқтату"),
            "поиск" to setOf("search", "іздеу", "найти"),
            "отправить" to setOf("send", "жіберу", "отправить"),
            "жібер" to setOf("send", "жіберу", "отправить"),
            "войти" to setOf("login", "sign in", "кіру", "войти"),
            "далее" to setOf("next", "келесі", "далее"),
            "назад" to setOf("back", "артқа", "назад"),
            "отмена" to setOf("cancel", "бас тарту", "отмена"),
            "настройки" to setOf("settings", "баптаулар", "настройки"),
            "скачать" to setOf("download", "жүктеу", "скачать"),
            "ок" to setOf("ok", "ок", "жақсы", "да", "yes")
        )

        val WIFI_TILES = setOf("wi-fi", "wifi", "вайфай")
        val BLUETOOTH_TILES = setOf("bluetooth", "блютуз")
        val GPS_TILES = setOf("геоданные", "орналасу", "location", "gps", "местоположение")
        val HOTSPOT_TILES = setOf("мобильная точка доступа", "точка доступа", "хотспот", "hotspot", "мобильді хотспот")
        val MOBILE_DATA_TILES = setOf("мобильные данные", "мобильді деректер", "mobile data", "деректер")
        val AIRPLANE_TILES = setOf("авиарежим", "ұшақ режимі", "airplane mode", "режим полета")
        val ROTATION_TILES = setOf("автоповорот", "автоайналдыру", "auto rotate")
        val DND_TILES = setOf("не беспокоить", "мазаламау", "do not disturb")

        val SEPARATORS = Regex("[\\s,.!?;:%\\-—«»\"]+")
        val TYPE_AND_WRITE = Regex(
            "^(мынандай\\s+жаз|былай\\s+(деп\\s+)?жаз|жаз|напиши|введи|вбей|type|write)(?=$|[\\s,:])",
            RegexOption.IGNORE_CASE
        )
        val COPY = Regex("^(көшір|скопируй|copy)(?=$|[\\s,:])", RegexOption.IGNORE_CASE)

        val LEADING = setOf(
            "и", "в", "на", "мне", "пожалуйста", "открой", "найди", "поищи", "напиши",
            "введи", "вбей", "включи", "запрос", "аш", "ашып", "және", "да", "жаз",
            "тап", "ізде", "open", "search", "find"
        )
        val TRAILING = setOf(
            "и", "в", "на", "пожалуйста", "открой", "найди", "поищи", "напиши", "включи",
            "аш", "жаз", "жазып", "тап", "ізде", "іздеп", "бер", "деп", "және"
        )
        val MUSIC_WORDS = setOf(
            "музыка", "музыку", "музыканы", "песня", "песню", "трек", "тректі",
            "ән", "әнді", "әнін", "әуен", "әуенді", "өлең", "өлеңді", "өлеңін",
            "music", "song", "track"
        )
        val PLAY_FILLER = setOf(
            "включи", "поставь", "сыграй", "играй", "запусти", "найди", "қос", "қосшы",
            "ойнат", "қой", "тап", "бер", "мне", "маған", "пожалуйста", "play"
        )

        val NUMBERS = mapOf(
            "один" to 1, "одну" to 1, "одна" to 1, "два" to 2, "две" to 2, "три" to 3,
            "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8,
            "девять" to 9, "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12,
            "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
            "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18,
            "девятнадцать" to 19, "двадцать" to 20, "тридцать" to 30, "сорок" to 40,
            "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
            "восемьдесят" to 80, "девяносто" to 90, "сто" to 100,
            "бір" to 1, "екі" to 2, "үш" to 3, "төрт" to 4, "бес" to 5, "алты" to 6,
            "жеті" to 7, "сегіз" to 8, "тоғыз" to 9, "он" to 10, "жиырма" to 20,
            "отыз" to 30, "қырық" to 40, "елу" to 50, "алпыс" to 60, "жетпіс" to 70,
            "сексен" to 80, "тоқсан" to 90, "жүз" to 100
        )
    }
}
