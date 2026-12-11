package com.aura.launcher.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.aura.launcher.model.NotificationItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks recent notifications so Aura can read or summarize incoming messages on command.
 */
class AuraNotificationListener : NotificationListenerService() {

    companion object {
        private val _recentNotifications = MutableStateFlow<List<NotificationItem>>(emptyList())
        val recentNotifications: StateFlow<List<NotificationItem>> = _recentNotifications.asStateFlow()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        refreshActiveNotifications()
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshActiveNotifications()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshActiveNotifications()
    }

    private fun refreshActiveNotifications() {
        val pm = packageManager
        val list = runCatching { activeNotifications }.getOrNull()
            ?.filter { it.packageName != packageName }
            ?.mapNotNull { sbn ->
                val extras = sbn.notification.extras
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                if (title.isBlank() && text.isBlank()) return@mapNotNull null
                val appLabel = runCatching {
                    val ai = pm.getApplicationInfo(sbn.packageName, 0)
                    pm.getApplicationLabel(ai).toString()
                }.getOrDefault(sbn.packageName)

                NotificationItem(
                    packageName = sbn.packageName,
                    appName = appLabel,
                    title = title,
                    text = text,
                    postTime = sbn.postTime
                )
            }
            ?.sortedByDescending { it.postTime }
            ?.take(20)
            .orEmpty()

        _recentNotifications.value = list
    }
}
