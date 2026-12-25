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

/** Выполняет голосовую команду (русский и казахский) и возвращает короткий статус. */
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

        // Диктовка идёт первой: внутри текста могут быть слова других команд
        COPY.find(phrase)?.let { return copy(phrase.substring(it.range.last + 1)) }

        // «Вставь» и «закрой» стоят первым или последним словом («ютубты жап»)
        val core = words.dropLastWhile { it in POLITE }
        val edges = listOfNotNull(core.firstOrNull(), core.lastOrNull())
        if (edges.any { it in PASTE_WORDS }) return paste()
        if (edges.any { it in CLOSE_WORDS }) return closeApp()

        // Поиск идёт до остальных команд: запрос может содержать любые слова
        val youtube = words.indexOfFirst { it.startsWithAny("ютуб", "ютюб", "youtube") }
        if (youtube >= 0) return search(words, youtube, youtube = true)
        val browser = words.indexOfFirst {
            it.startsWithAny("браузер", "гугл", "google", "хром", "chrome")
        }
        if (browser >= 0) return search(words, browser, youtube = false)

        // Приложение по имени; если такого нет, пробуем системные команды ниже
        val appName = appName(core)
        if (appName != null) openApp(appName)?.let { return it }

        return when {
            // Точка доступа строго до Wi-Fi
            text.hasAny(
                "хотспот", "хот спот", "hotspot", "точк", "нүкте", "раздач", "раздай", "модем"
            ) -> hotspot()
            text.hasAny("wi-fi", "wifi", "вайфай", "вай фай", "вай-фай") -> wifi()
            text.contains("таймер") -> timer(numbers(words))
            text.contains("фонар") ||
                words.any { it in setOf("шам", "шамды", "қолшам", "қолшамды") } -> torch(text)
            text.hasAny(
                "яркост", "ярче", "жарық", "автожарық", "автодатчик", "авто датчик", "авто-датчик"
            ) -> brightness(text, numbers(words))
            else -> music(words)
                ?: if (appName != null) "Приложение «$appName» не найдено"
                else "Не понял команду"
        }
    }

    // ---------- Текст ----------

    private fun copy(value: String): String {
        val clean = value.trim(' ', ',', ':', '-', '—')
        if (clean.isEmpty()) return "Нечего копировать"
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ENBIS", clean))
        lastCopied = clean
        return "Скопировано в буфер обмена"
    }

    // ---------- Вставка и закрытие ----------

    private fun paste(): String {
        val service = EnbisAccessibilityService.instance
            ?: return "Включите ENBIS в специальных возможностях"
        return if (service.pasteClipboard(lastCopied)) "Текст вставлен"
        else "Не вставил: выберите поле ввода"
    }

    private fun closeApp(): String {
        val service = EnbisAccessibilityService.instance
            ?: return "Включите ENBIS в специальных возможностях"
        return if (service.goHome()) "Свернул на главный экран"
        else "Не удалось свернуть приложение"
    }

    // ---------- Открытие приложений ----------

    /** Имя из «открой ...» или «... аш»; null, если это не команда открытия. */
    private fun appName(words: List<String>): String? {
        val name = when {
            words.firstOrNull() in OPEN_FIRST -> words.drop(1)
            words.lastOrNull() in OPEN_LAST -> words.dropLast(1)
            else -> return null
        }
        return name.filterNot { it in APP_FILLER }.joinToString(" ").ifEmpty { null }
    }

    /** Возвращает статус или null, если подходящего приложения нет. */
    private fun openApp(name: String): String? {
        val manager = context.packageManager
        val apps = manager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PackageManager.ResolveInfoFlags.of(0)
        )

        val spoken = normalize(name)
        val stemmed = stem(name)
        val variants = mutableSetOf(spoken, stemmed)
        // Казахские окончания винительного падежа: «телеграмды»
        if (KAZAKH_ENDINGS.any { spoken.endsWith(it) }) variants.add(spoken.dropLast(2))
        APP_ALIASES.forEach { (russian, latin) ->
            if (variants.any { it == stem(russian) }) variants.add(latin)
        }
        variants.remove("")

        // Меньшее число означает более точное совпадение
        fun score(label: String): Int? {
            val full = normalize(label)
            return when {
                full == spoken -> 0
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

        val (_, label, activity) = best
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(activity.packageName, activity.name)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
        return if (launch(intent)) "Открываю: $label" else "Не удалось открыть: $label"
    }

    private fun normalize(value: String) =
        value.lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }

    /** Убирает падежные гласные: «камеру» и «камера» дают «камер». */
    private fun stem(value: String) = value.split(SEPARATORS).joinToString("") {
        val word = normalize(it)
        if (word.length >= 4) word.trimEnd('а', 'я', 'у', 'ю', 'ы', 'и') else word
    }

    // ---------- YouTube и браузер ----------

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
            !opened -> "$name: не удалось открыть"
            query.isEmpty() -> "Открываю: $name"
            else -> "$name: $query"
        }
    }

    // ---------- Сеть ----------

    private fun hotspot(): String {
        val direct = launch(Intent("android.settings.TETHER_SETTINGS")) ||
            launch(
                Intent().setClassName(
                    "com.android.settings", "com.android.settings.TetherSettings"
                )
            )
        if (direct) return "Открыты настройки точки доступа"
        return if (launch(Intent(Settings.ACTION_WIRELESS_SETTINGS))) {
            "Выберите «Точка доступа» в настройках"
        } else {
            "Настройте точку доступа в Modes & Routines"
        }
    }

    private fun wifi(): String {
        val opened = launch(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)) ||
            launch(Intent(Settings.ACTION_WIFI_SETTINGS))
        return if (opened) "Открыта панель Wi-Fi" else "Не удалось открыть Wi-Fi"
    }

    // ---------- Таймер ----------

    private fun timer(words: List<String>): String {
        var seconds = 0L
        words.forEachIndexed { i, word ->
            val previous = words.getOrNull(i - 1)
            val unit = when {
                word.startsWith("полчаса") -> 1800L
                word.startsWithAny("час", "сағат") -> 3600L
                word.startsWith("мин") -> 60L
                word.startsWith("сек") -> 1L
                else -> return@forEachIndexed
            }
            seconds += when {
                word.startsWith("полчаса") -> unit
                previous == "жарты" || previous == "пол" -> unit / 2
                else -> (previous?.toLongOrNull() ?: 1L) * unit
            }
        }
        // Число без единицы измерения считаем минутами
        if (seconds == 0L) {
            seconds = (words.firstNotNullOfOrNull { it.toLongOrNull() } ?: 0L) * 60
        }
        if (seconds !in 1L..86400L) return "Назовите время таймера до 24 часов"

        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds.toInt())
            .putExtra(AlarmClock.EXTRA_MESSAGE, "ENBIS")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return try {
            context.startActivity(intent)
            "Таймер: " + duration(seconds)
        } catch (e: ActivityNotFoundException) {
            "Приложение часов не найдено"
        } catch (e: SecurityException) {
            "Нет разрешения SET_ALARM для таймера"
        }
    }

    private fun duration(total: Long): String = listOf(
        total / 3600 to "ч", total % 3600 / 60 to "мин", total % 60 to "с"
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
        } ?: return "Фонарик не найден"
        camera.setTorchMode(id, on)
        return if (on) "Фонарик включён" else "Фонарик выключен"
    }

    // ---------- Яркость ----------

    private fun brightness(text: String, words: List<String>): String {
        if (!Settings.System.canWrite(context)) return "Нет права менять настройки (Доступы)"
        val resolver = context.contentResolver

        fun setMode(mode: Int) =
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)

        if (text.hasAny("авто", "датчик")) {
            val off = text.hasAny(*OFF)
            setMode(
                if (off) Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                else Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            )
            return if (off) "Автояркость выключена" else "Автояркость включена"
        }

        val number = words.firstNotNullOfOrNull { it.toIntOrNull() }
        val down = text.hasAny("уменьш", "убав", "пониз", "темнее", "азайт", "төмендет")
        val up = text.hasAny(
            "увелич", "прибав", "повыс", "добав", "ярче", "көбейт", "көбит", "жоғарылат"
        )
        // «до 30» и «30-ға дейін» задают точное значение
        val exact = number != null && ("до" in words || "дейін" in words)
        val current = Settings.System.getInt(
            resolver, Settings.System.SCREEN_BRIGHTNESS, 128
        ) * 100f / 255f

        val percent = when {
            text.hasAny("максим") -> 100
            text.hasAny("миним") -> 1
            exact -> number!!
            down -> (current - (number ?: 10)).roundToInt()
            up -> (current + (number ?: 10)).roundToInt()
            number != null -> number
            else -> return "Назовите яркость в процентах"
        }.coerceIn(1, 100)

        setMode(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(
            resolver, Settings.System.SCREEN_BRIGHTNESS,
            (percent * 255f / 100f).roundToInt()
        )
        return "Яркость $percent%"
    }

    // ---------- Музыка ----------

    private fun music(words: List<String>): String? {
        fun has(vararg stems: String) = words.any { it.startsWithAny(*stems) }
        val musicWord = words.any { it in MUSIC_WORDS }

        return when {
            has("следующ", "келесі", "дальше") ->
                key(KeyEvent.KEYCODE_MEDIA_NEXT, "Следующий трек")
            has("предыдущ", "алдыңғы") ->
                key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Предыдущий трек")
            has("пауз", "кідірт", "тоқтат", "останови", "стоп") ||
                (musicWord && has(*OFF)) ->
                key(KeyEvent.KEYCODE_MEDIA_PAUSE, "Пауза")
            has("продолж", "жалғастыр", "возобнов") ->
                key(KeyEvent.KEYCODE_MEDIA_PLAY, "Продолжаю")
            musicWord || has("сыграй", "ойнат") -> {
                val title = words.filterNot { it in PLAY_FILLER || it in MUSIC_WORDS }
                    .joinToString(" ")
                if (title.isEmpty()) key(KeyEvent.KEYCODE_MEDIA_PLAY, "Включаю музыку")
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
        return if (launch(intent)) "Ищу: $title" else "Нет плеера с поиском музыки"
    }

    // ---------- Общее ----------

    private fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    /** Заменяет числительные цифрами: «двадцать пять», «он бес» -> 25, 15. */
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
        /** Последний продиктованный текст: запас для вставки из фона. */
        @Volatile
        var lastCopied: String? = null

        val POLITE = setOf("ет", "бер", "пожалуйста")
        val PASTE_WORDS = setOf("вставь", "вставить", "выставит")
        val CLOSE_WORDS = setOf("закрой", "закрыть", "жап", "жапшы", "жабу")
        val OPEN_FIRST = setOf("открой", "открыть", "запусти")
        val OPEN_LAST = setOf("аш", "ашшы", "ашу", "ашып")
        val APP_FILLER = setOf(
            "приложение", "программу", "қосымша", "қосымшаны", "қосымшасын",
            "мне", "маған", "пожалуйста"
        )
        val KAZAKH_ENDINGS = listOf("ды", "ді", "ты", "ті", "ны", "ні")

        // Русское произношение латинских названий
        val APP_ALIASES = mapOf(
            "телеграм" to "telegram", "телеграмм" to "telegram",
            "ватсап" to "whatsapp", "вотсап" to "whatsapp", "вацап" to "whatsapp",
            "инстаграм" to "instagram", "тикток" to "tiktok", "тик ток" to "tiktok",
            "спотифай" to "spotify", "вайбер" to "viber", "зум" to "zoom",
            "нетфликс" to "netflix", "фейсбук" to "facebook"
        )

        val SEPARATORS = Regex("[\\s,.!?;:%\\-—«»\"]+")
        val COPY = Regex(
            "^(напиши|былай\\s+(деп\\s+)?жаз)(?=$|[\\s,:])", RegexOption.IGNORE_CASE
        )
        val OFF = arrayOf("выключ", "отключ", "погаси", "өшір", "сөндір")

        val LEADING = setOf(
            "и", "в", "на", "мне", "пожалуйста", "открой", "найди", "поищи", "напиши",
            "введи", "вбей", "включи", "запрос", "аш", "ашып", "және", "да", "жаз",
            "тап", "ізде"
        )
        val TRAILING = setOf(
            "и", "в", "на", "пожалуйста", "открой", "найди", "поищи", "напиши", "включи",
            "аш", "жаз", "жазып", "тап", "ізде", "іздеп", "бер", "деп", "және"
        )
        val MUSIC_WORDS = setOf(
            "музыка", "музыку", "музыканы", "песня", "песню", "трек", "тректі",
            "ән", "әнді", "әнін", "әуен", "әуенді"
        )
        val PLAY_FILLER = setOf(
            "включи", "поставь", "сыграй", "играй", "запусти", "найди", "қос", "қосшы",
            "ойнат", "қой", "тап", "бер", "мне", "маған", "пожалуйста"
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
