package com.enbis.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Соңғы хабарламаларды ұстап, дауыстап оқып беруге арналған сервис. */
class EnbisNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        if (item.packageName == packageName) return
        if (item.isOngoing) return

        val extras = item.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (title.isEmpty() && text.isEmpty()) return

        val appName = try {
            val info = packageManager.getApplicationInfo(item.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            ""
        }

        val entry = Entry(appName, title, text)
        synchronized(history) {
            history.removeAll { it.app == entry.app && it.title == entry.title && it.text == entry.text }
            history.add(0, entry)
            while (history.size > 5) history.removeAt(history.lastIndex)
        }
    }

    data class Entry(val app: String, val title: String, val text: String) {
        fun spoken(): String = buildString {
            if (app.isNotEmpty()) append("$app. ")
            if (title.isNotEmpty()) append("$title: ")
            append(text)
        }.trim()
    }

    companion object {
        private val history = ArrayList<Entry>()

        fun latest(): Entry? = synchronized(history) { history.firstOrNull() }

        fun recentSummary(limit: Int = 3): String {
            val items = synchronized(history) { history.take(limit) }
            if (items.isEmpty()) return "Жаңа хабарлама жоқ"
            return items.joinToString(". ") { it.spoken() }
        }
    }
}
