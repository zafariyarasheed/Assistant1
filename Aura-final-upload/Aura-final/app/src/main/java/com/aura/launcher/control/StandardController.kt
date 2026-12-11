package com.aura.launcher.control

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.aura.launcher.data.AppRepository
import com.aura.launcher.data.ContactsHelper
import com.aura.launcher.receiver.AuraDeviceAdminReceiver
import com.aura.launcher.service.AuraAccessibilityService
import com.aura.launcher.service.AuraNotificationListener
import java.net.URLEncoder

/**
 * Standard Android controller: uses Android intents, Contacts/Phone permissions,
 * CameraManager, AudioManager, NotificationListener, and AuraAccessibilityService.
 */
class StandardController(
    private val context: Context,
    private val appRepository: AppRepository,
    private val contactsHelper: ContactsHelper
) {
    private var torchEnabled = false

    fun hasCallPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

    fun isDeviceAdminActive(): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isAdminActive(ComponentName(context, AuraDeviceAdminReceiver::class.java))
    }

    suspend fun execute(action: DeviceAction): ActionResult? {
        val acc = AuraAccessibilityService.instance.value

        return when (action) {
            is DeviceAction.CallContact -> callContact(action.query)
            is DeviceAction.DialNumber -> placeCall(action.number, action.number)
            is DeviceAction.OpenApp -> openApp(action.appName)
            is DeviceAction.TapText -> {
                if (acc == null) return null
                val ok = acc.tapByText(action.text)
                ActionResult(
                    ok,
                    if (ok) "Tapped '${action.text}'" else "Could not find '${action.text}' on screen",
                    "Standard-Accessibility"
                )
            }
            is DeviceAction.TapCoords -> {
                if (acc == null) return null
                val ok = acc.tapCoordinates(action.x, action.y)
                ActionResult(ok, if (ok) "Tapped (${action.x.toInt()}, ${action.y.toInt()})" else "Tap failed", "Standard-Accessibility")
            }
            is DeviceAction.TypeText -> {
                if (acc == null) return null
                val ok = acc.inputText(action.text)
                ActionResult(
                    ok,
                    if (ok) "Typed '${action.text}'" else "No active text field found on screen",
                    "Standard-Accessibility"
                )
            }
            is DeviceAction.Scroll -> {
                if (acc == null) return null
                val ok = acc.scrollDirection(action.down)
                ActionResult(ok, if (ok) "Scrolled ${if (action.down) "down" else "up"}" else "Scroll failed", "Standard-Accessibility")
            }
            is DeviceAction.SystemAction -> {
                if (action.name.equals("lock", ignoreCase = true)) {
                    // Prefer Accessibility GLOBAL_ACTION_LOCK_SCREEN (preserves fingerprint/face unlock),
                    // then fallback to DevicePolicyManager.lockNow() if Device Admin is enabled.
                    if (acc != null && acc.performSystemAction("lock")) {
                        return ActionResult(true, "Phone locked.", "Standard-Accessibility")
                    }
                    if (isDeviceAdminActive()) {
                        val dpm = context.getSystemService(DevicePolicyManager::class.java)
                        dpm?.lockNow()
                        return ActionResult(true, "Phone locked via Device Admin.", "Standard-DeviceAdmin")
                    }
                    return null
                }
                if (acc == null) return null
                val ok = acc.performSystemAction(action.name)
                ActionResult(ok, if (ok) "Performed ${action.name}" else "System action '${action.name}' unavailable", "Standard-Accessibility")
            }
            is DeviceAction.ToggleFlashlight -> toggleFlashlight(action.enable)
            is DeviceAction.SetVolume -> adjustVolume(action.direction)
            is DeviceAction.ToggleWifi -> openWifiSettings(action.enable)
            is DeviceAction.ToggleBluetooth -> openBluetoothSettings()
            is DeviceAction.SetAlarm -> setAlarm(action.hour, action.minute, action.label)
            is DeviceAction.SetTimer -> setTimer(action.seconds, action.label)
            is DeviceAction.OpenUrl -> openUrl(action.url)
            is DeviceAction.SearchWebIntent -> openSearch(action.query)
            is DeviceAction.PlayYouTube -> playYouTube(action.query)
            is DeviceAction.SendWhatsApp -> sendWhatsApp(action.contactOrPhone, action.message)
            is DeviceAction.ReadScreen -> {
                if (acc == null) {
                    ActionResult(false, "Accessibility service is not enabled yet.", "Standard-Accessibility")
                } else {
                    val summary = acc.dumpScreenSummary()
                    ActionResult(true, "Screen context captured.", "Standard-Accessibility", data = summary)
                }
            }
            is DeviceAction.ReadNotifications -> readNotifications()
            is DeviceAction.RunShell -> null // Delegated to Shizuku/Root
        }
    }

    private suspend fun callContact(query: String): ActionResult {
        val cleanDigits = query.filter { it.isDigit() || it == '+' }
        if (cleanDigits.length >= 7 && query.none { it.isLetter() }) {
            return placeCall(cleanDigits, cleanDigits)
        }
        if (!contactsHelper.hasContactsPermission()) {
            return ActionResult(false, "Contacts permission required to look up '$query'. Please grant it in Control Center.", "Standard")
        }
        val matches = contactsHelper.findContacts(query)
        if (matches.isEmpty()) {
            return ActionResult(false, "No contact found matching '$query'.", "Standard")
        }
        val best = matches.first()
        val note = if (matches.size > 1) {
            " (Also matched: ${matches.drop(1).take(2).joinToString { it.name }})"
        } else ""
        val result = placeCall(best.phoneNumber, best.name)
        return result.copy(message = result.message + note)
    }

    private fun placeCall(number: String, displayName: String): ActionResult {
        val uri = Uri.parse("tel:${Uri.encode(number)}")
        return if (hasCallPermission()) {
            val intent = Intent(Intent.ACTION_CALL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionResult(true, "Calling $displayName ($number)...", "Standard-Phone")
        } else {
            val intent = Intent(Intent.ACTION_DIAL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionResult(true, "Opened dialer for $displayName ($number). Grant Phone permission for instant direct calling.", "Standard-Dialer")
        }
    }

    private suspend fun openApp(appName: String): ActionResult {
        val match = appRepository.findBestMatch(appName)
            ?: return ActionResult(false, "Could not find installed app '$appName'.", "Standard")
        val launchIntent = context.packageManager.getLaunchIntentForPackage(match.packageName)
            ?: return ActionResult(false, "${match.label} cannot be launched directly.", "Standard")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return ActionResult(true, "Opened ${match.label}.", "Standard-Launcher")
    }

    private fun toggleFlashlight(enable: Boolean?): ActionResult {
        return runCatching {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = camManager.cameraIdList.firstOrNull { id ->
                camManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ActionResult(false, "No flashlight hardware found.", "Standard")

            val targetState = enable ?: !torchEnabled
            camManager.setTorchMode(cameraId, targetState)
            torchEnabled = targetState
            ActionResult(true, "Flashlight turned ${if (targetState) "ON" else "OFF"}.", "Standard-Hardware")
        }.getOrElse {
            ActionResult(false, "Flashlight error: ${it.message}", "Standard-Hardware")
        }
    }

    private fun adjustVolume(direction: String): ActionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (direction.lowercase()) {
            "up", "increase", "badhao" -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
            "down", "decrease", "kam" -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
            "mute", "silent" -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
            "max", "full" -> {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
            }
        }
        return ActionResult(true, "Adjusted media volume ($direction).", "Standard-Audio")
    }

    private fun openWifiSettings(enable: Boolean): ActionResult {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(intent)
        return ActionResult(
            true,
            "Opened Wi-Fi panel to switch ${if (enable) "ON" else "OFF"} (Android restricts silent Wi-Fi toggle without Shizuku/Root).",
            "Standard-Settings"
        )
    }

    private fun openBluetoothSettings(): ActionResult {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return ActionResult(true, "Opened Bluetooth settings.", "Standard-Settings")
    }

    private fun setAlarm(hour: Int, minute: Int, label: String): ActionResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            val timeStr = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
            ActionResult(true, "Alarm set for $timeStr ($label).", "Standard-Clock")
        }.getOrElse {
            ActionResult(false, "Could not set alarm: ${it.message}", "Standard-Clock")
        }
    }

    private fun setTimer(seconds: Int, label: String): ActionResult {
        val secs = seconds.coerceIn(1, 24 * 60 * 60)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, secs)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            val human = when {
                secs >= 3600 -> "${secs / 3600} ghante ${(secs % 3600) / 60} min"
                secs >= 60 -> "${secs / 60} min ${secs % 60} sec"
                else -> "$secs sec"
            }
            ActionResult(true, "Reminder/timer set for $human ($label).", "Standard-Clock")
        }.getOrElse {
            ActionResult(false, "Could not set timer: ${it.message}", "Standard-Clock")
        }
    }

    private fun openUrl(url: String): ActionResult {
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return ActionResult(true, "Opened $normalized", "Standard-Browser")
    }

    private fun openSearch(query: String): ActionResult {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return openUrl("https://www.google.com/search?q=$encoded")
    }

    private fun playYouTube(query: String): ActionResult {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return ActionResult(true, "Searching YouTube for '$query'.", "Standard-Media")
    }

    private suspend fun sendWhatsApp(contactOrPhone: String, message: String): ActionResult {
        var phone = contactOrPhone.filter { it.isDigit() || it == '+' }
        var displayName = contactOrPhone

        if (phone.length < 7 && contactsHelper.hasContactsPermission()) {
            val matches = contactsHelper.findContacts(contactOrPhone)
            if (matches.isNotEmpty()) {
                phone = matches.first().phoneNumber.filter { it.isDigit() }
                displayName = matches.first().name
            }
        }

        if (phone.length >= 7) {
            val cleanNumber = phone.removePrefix("+")
            val encodedMsg = URLEncoder.encode(message, "UTF-8")
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$cleanNumber&text=$encodedMsg")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(intent)
                ActionResult(true, "Opened WhatsApp chat with $displayName with message pre-filled.", "Standard-WhatsApp")
            }.getOrElse {
                openUrl("https://api.whatsapp.com/send?phone=$cleanNumber&text=$encodedMsg")
            }
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage("com.whatsapp")
            putExtra(Intent.EXTRA_TEXT, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(shareIntent)
            ActionResult(true, "Opened WhatsApp to send message to $displayName.", "Standard-WhatsApp")
        }.getOrElse {
            ActionResult(false, "WhatsApp is not installed or contact number wasn't found.", "Standard-WhatsApp")
        }
    }

    private fun readNotifications(): ActionResult {
        if (!AuraNotificationListener.isConnected.value) {
            return ActionResult(
                false,
                "Notification Access is not enabled. Enable it in Control Center to let Aura read messages.",
                "Standard-Notifications"
            )
        }
        val items = AuraNotificationListener.recentNotifications.value
        if (items.isEmpty()) {
            return ActionResult(true, "You have no active notifications right now.", "Standard-Notifications")
        }
        val summary = items.take(8).joinToString("\n") { item ->
            "• [${item.appName}] ${item.title}: ${item.text}"
        }
        return ActionResult(true, "Found ${items.size} active notifications.", "Standard-Notifications", data = summary)
    }
}
