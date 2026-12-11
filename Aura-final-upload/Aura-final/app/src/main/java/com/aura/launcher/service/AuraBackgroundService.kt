package com.aura.launcher.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aura.launcher.MainActivity
import com.aura.launcher.R
import com.aura.launcher.voice.BeepGuard

/**
 * Persistent background assistant service.
 * When Wake-Word Mode is enabled, continuously listens for the assistant's name (e.g. "Aura")
 * even when the screen is locked, wakes the display, unlocks keyguard, and executes commands hands-free.
 */
class AuraBackgroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "aura_background_channel"
        private const val NOTIFICATION_ID = 1001
        const val EXTRA_ASSISTANT_NAME = "assistant_name"
        const val EXTRA_USER_NAME = "user_name"
        const val EXTRA_WAKE_ENABLED = "wake_enabled"
        const val EXTRA_FROM_BOOT = "from_boot"

        @Volatile
        var isForegroundMicBusy: Boolean = false

        fun start(
            context: Context,
            assistantName: String = "Aura",
            userName: String = "Boss",
            wakeWordEnabled: Boolean = true,
            fromBoot: Boolean = false
        ) {
            val intent = Intent(context, AuraBackgroundService::class.java).apply {
                putExtra(EXTRA_ASSISTANT_NAME, assistantName)
                putExtra(EXTRA_USER_NAME, userName)
                putExtra(EXTRA_WAKE_ENABLED, wakeWordEnabled)
                putExtra(EXTRA_FROM_BOOT, fromBoot)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AuraBackgroundService::class.java))
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeRecognizer: SpeechRecognizer? = null
    private var assistantName: String = "Aura"
    private var userName: String = "Boss"
    private var wakeEnabled: Boolean = true
    private var isListeningCycle = false
    private var errorStreak = 0
    private val beepGuard by lazy { BeepGuard(this) }

    private val restartRunnable = Runnable {
        if (wakeEnabled && !isForegroundMicBusy) {
            startWakeCycle()
        } else if (wakeEnabled) {
            scheduleNextCycle(1200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        assistantName = intent?.getStringExtra(EXTRA_ASSISTANT_NAME)?.takeIf { it.isNotBlank() } ?: "Aura"
        userName = intent?.getStringExtra(EXTRA_USER_NAME)?.takeIf { it.isNotBlank() } ?: "Boss"
        wakeEnabled = intent?.getBooleanExtra(EXTRA_WAKE_ENABLED, true) ?: true
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) ?: false

        ensureChannel()
        val notification = buildNotification(assistantName, userName, wakeEnabled)

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fgsType = if (!fromBoot && wakeEnabled && hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            runCatching {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (wakeEnabled && hasMicPerm && !fromBoot) {
            scheduleNextCycle(500L)
        } else {
            stopWakeCycle()
        }

        return START_STICKY
    }

    private fun scheduleNextCycle(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun startWakeCycle() {
        if (!wakeEnabled || isForegroundMicBusy || isListeningCycle) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        stopWakeCycle()
        isListeningCycle = true
        beepGuard.muteFor(1500L) // start-of-listening beep

        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
        if (recognizer == null) {
            isListeningCycle = false
            scheduleNextCycle(2500L)
            return
        }
        wakeRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { beepGuard.muteFor(300L) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { beepGuard.muteFor(900L) } // end-of-listening beep

            override fun onError(error: Int) {
                isListeningCycle = false
                beepGuard.muteFor(900L)
                errorStreak++
                // Back off while nothing is happening so we don't restart the recognizer (and beep) non-stop
                val backoff = (600L * errorStreak).coerceAtMost(2500L)
                scheduleNextCycle(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1500L else backoff)
            }

            override fun onResults(results: Bundle?) {
                isListeningCycle = false
                beepGuard.muteFor(900L)
                errorStreak = 0
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (spoken.isNotEmpty() && !handleWakeTranscript(spoken)) {
                    scheduleNextCycle(350L)
                } else if (spoken.isEmpty()) {
                    scheduleNextCycle(450L)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty() && containsWakeWord(partial)) {
                    // Wait slightly for final phrase, or wake immediately if just the name was called
                    val trailing = extractTrailingCommand(partial)
                    if (trailing.isEmpty() && partial.split(" ").size <= 2) {
                        isListeningCycle = false
                        stopWakeCycle()
                        wakeDeviceAndLaunch(null)
                    }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { recognizer.startListening(intent) }.onFailure {
            isListeningCycle = false
            scheduleNextCycle(2000L)
        }
    }

    private fun stopWakeCycle() {
        isListeningCycle = false
        runCatching {
            wakeRecognizer?.stopListening()
            wakeRecognizer?.destroy()
        }
        wakeRecognizer = null
    }

    private fun handleWakeTranscript(spoken: String): Boolean {
        if (!containsWakeWord(spoken)) return false
        val trailingCommand = extractTrailingCommand(spoken)
        stopWakeCycle()
        wakeDeviceAndLaunch(trailingCommand.ifBlank { null })
        return true
    }

    private fun containsWakeWord(text: String): Boolean {
        val lower = text.lowercase()
        val base = assistantName.lowercase().trim()
        val variants = buildSet {
            add(base)
            if (base == "aura") {
                addAll(listOf("aura", "hey aura", "ok aura", "hello aura", "ora", "aurora", "aora"))
            } else {
                add("hey $base")
                add("ok $base")
                add("hello $base")
            }
        }
        return variants.any { v -> lower.contains(v) }
    }

    private fun extractTrailingCommand(spoken: String): String {
        val base = Regex.escape(assistantName.trim())
        val regex = Regex("(?i).*?(?:hey|ok|hello)?\\s*(?:$base|ora|aurora|aora)\\b[,\\s]*(.*)$")
        val match = regex.find(spoken.trim())
        return match?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun wakeDeviceAndLaunch(command: String?) {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            val wl = pm?.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "AuraLauncher:WakeWordLock"
            )
            wl?.acquire(6000L)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_WAKE_TRIGGERED, true)
            if (!command.isNullOrBlank()) {
                putExtra(MainActivity.EXTRA_WAKE_COMMAND, command)
            } else {
                putExtra(MainActivity.EXTRA_START_VOICE, true)
            }
        }
        startActivity(launchIntent)
        scheduleNextCycle(3500L)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(restartRunnable)
        stopWakeCycle()
        beepGuard.unmuteNow()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Aura Background Assistant",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps Aura AI Assistant & Wake Word active in the background"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(assistantName: String, userName: String, wakeOn: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_START_VOICE, true)
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusDesc = if (wakeOn) {
            "Say \"$assistantName\" anytime (even on lockscreen)"
        } else {
            "Ready for $userName — Tap to speak or command"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aura_orb)
            .setContentTitle("$assistantName AI Active")
            .setContentText(statusDesc)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingOpen)
            .addAction(R.drawable.ic_aura_orb, "Speak Now", pendingOpen)
            .build()
    }
}
