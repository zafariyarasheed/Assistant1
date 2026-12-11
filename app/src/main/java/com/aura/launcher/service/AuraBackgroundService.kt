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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.aura.launcher.AuraApplication
import com.aura.launcher.ai.AiApiClient
import com.aura.launcher.ai.Speaker
import com.aura.launcher.model.AiProvider
import com.aura.launcher.model.AuraConfig
import com.aura.launcher.voice.BeepGuard
import com.aura.launcher.voice.GuestVoiceStore
import com.aura.launcher.voice.SpeakerRegistry
import com.aura.launcher.voice.SpeakerVerifier
import com.aura.launcher.voice.WakeAudioListener
import com.aura.launcher.voice.WavUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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

    private val svcScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val auraApp get() = application as AuraApplication
    private val verifier = SpeakerVerifier()
    private val guestStore by lazy { GuestVoiceStore(this) }
    private val apiClient = AiApiClient()
    private var audioListener: WakeAudioListener? = null
    private val processing = AtomicBoolean(false)
    private var commandRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var speakUntil = 0L
    @Volatile private var conversationUntil = 0L
    @Volatile private var commandListening = false

    /**
     * Decides every few seconds which listening mode to use:
     *  - VOICE-AUTH mode (Gemini key + at least one enrolled voice): own AudioRecord loop, no beeps,
     *    only enrolled voices are transcribed, so strangers are ignored and their audio never leaves the phone.
     *  - CLASSIC mode: Android SpeechRecognizer wake loop (works for anyone, limited permissions).
     */
    private val restartRunnable = Runnable {
        svcScope.launch {
            val cfg = runCatching { auraApp.preferences.configFlow.first() }.getOrNull()
            val useAudio = cfg != null && wakeEnabled &&
                cfg.aiProvider == AiProvider.GEMINI && cfg.apiKey.isNotBlank() &&
                SpeakerRegistry.hasAnyVoice(cfg, guestStore.list())
            mainHandler.post {
                if (!wakeEnabled) return@post
                if (useAudio) {
                    if (isListeningCycle) stopWakeCycle()
                    ensureAudioPipeline()
                    scheduleNextCycle(6000L) // watchdog: re-check settings, restart if the pipeline died
                } else {
                    stopAudioPipeline()
                    if (!isForegroundMicBusy && !commandListening) startWakeCycle() else scheduleNextCycle(1200L)
                }
            }
        }
    }

    private fun ensureAudioPipeline() {
        if (audioListener?.isRunning() == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        audioListener = WakeAudioListener(
            paused = { isForegroundMicBusy || System.currentTimeMillis() < speakUntil || !wakeEnabled },
            onUtterance = { pcm -> onUtterance(pcm) }
        ).also { it.start() }
    }

    private fun stopAudioPipeline() {
        audioListener?.stop()
        audioListener = null
    }

    private fun onUtterance(pcm: ShortArray) {
        if (!processing.compareAndSet(false, true)) return
        svcScope.launch {
            try {
                handleUtterance(pcm)
            } catch (_: Throwable) {
                // never crash the always-on service because of one bad utterance
            } finally {
                processing.set(false)
            }
        }
    }

    private suspend fun handleUtterance(pcm: ShortArray) {
        val cfg = auraApp.preferences.configFlow.first()
        if (!(cfg.isOwnerUnlocked || cfg.isDeviceApproved)) return
        val embedding = verifier.extractEmbedding(pcm) ?: return
        // Voice gate: unknown voices are dropped here, before anything is sent to the cloud.
        val match = SpeakerRegistry.match(cfg, guestStore.list(), embedding, verifier) ?: return
        val text = apiClient.transcribeAudio(cfg, WavUtil.pcmToWav(pcm)).getOrNull()?.trim().orEmpty()
        if (text.isBlank() || text.contains("NO_SPEECH", ignoreCase = true)) return

        val hasWake = containsWakeWord(text)
        if (!hasWake && System.currentTimeMillis() > conversationUntil) return
        val command = if (hasWake) extractTrailingCommand(text) else text
        if (command.isBlank()) {
            speak(cfg, "Ji ${match.name}, boliye?")
            conversationUntil = System.currentTimeMillis() + 9000L
            return
        }
        val role = if (match.isOwner) Speaker.OWNER else Speaker.GUEST
        val reply = runCommand(cfg, command, role, match.name)
        speak(cfg, reply)
        conversationUntil = System.currentTimeMillis() + 8000L
    }

    private suspend fun runCommand(cfg: AuraConfig, text: String, speaker: Speaker, name: String): String {
        if (!(cfg.isOwnerUnlocked || cfg.isDeviceApproved)) return "Pehle Owner se approval lelo."
        val wl = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AuraLauncher:Command")
                ?.also { it.acquire(45_000L) }
        }.getOrNull()
        return try {
            auraApp.auraBrain.processCommand(text, cfg, {}, speaker, name).replyText
        } catch (t: Throwable) {
            "Kuch gadbad ho gayi: ${t.message?.take(60)}"
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }
    }

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("en", "IN"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.US)
                }
                tts?.setSpeechRate(1.02f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { speakUntil = System.currentTimeMillis() + 350L }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { speakUntil = System.currentTimeMillis() + 350L }
                })
                ttsReady = true
            }
        }
    }

    /** Speaks [text] and keeps the microphone released until it is finished (so Aura never hears itself). */
    private fun speak(cfg: AuraConfig, text: String) {
        if (!cfg.ttsEnabled || !ttsReady) return
        val clean = text.replace(Regex("[•\\-*`#]"), " ").replace(Regex("\\s+"), " ").trim().take(450)
        if (clean.isEmpty()) return
        speakUntil = System.currentTimeMillis() + (clean.length * 85L + 1800L).coerceAtMost(30_000L)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "aura_svc_${System.currentTimeMillis()}")
    }

    override fun onCreate() {
        super.onCreate()
        initTts()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // App swiped away from recents: bring the always-listening service straight back.
        if (wakeEnabled) {
            runCatching { start(applicationContext, assistantName, userName, true, false) }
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

    /** Classic mode: the wake word was heard. The command is handled right here in the service (no Activity needed). */
    private fun wakeDeviceAndLaunch(command: String?) {
        svcScope.launch {
            val cfg = runCatching { auraApp.preferences.configFlow.first() }.getOrNull()
            if (cfg == null) {
                mainHandler.post { scheduleNextCycle(1500L) }
                return@launch
            }
            if (!command.isNullOrBlank()) {
                val reply = runCommand(cfg, command, Speaker.UNVERIFIED, "")
                speak(cfg, reply)
                mainHandler.post { scheduleNextCycle(3000L) }
            } else {
                speak(cfg, "Ji ${cfg.userName}, boliye?")
                while (System.currentTimeMillis() < speakUntil) delay(120L)
                mainHandler.post { startCommandRecognizer() }
            }
        }
    }

    private fun startCommandRecognizer() {
        if (isForegroundMicBusy || !SpeechRecognizer.isRecognitionAvailable(this)) {
            scheduleNextCycle(1500L)
            return
        }
        commandListening = true
        beepGuard.muteFor(1500L)
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
        if (recognizer == null) {
            commandListening = false
            scheduleNextCycle(2000L)
            return
        }
        commandRecognizer = recognizer
        fun finish() {
            commandListening = false
            runCatching { recognizer.destroy() }
            if (commandRecognizer === recognizer) commandRecognizer = null
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { beepGuard.muteFor(300L) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { beepGuard.muteFor(900L) }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                beepGuard.muteFor(900L)
                finish()
                scheduleNextCycle(800L)
            }
            override fun onResults(results: Bundle?) {
                beepGuard.muteFor(900L)
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                finish()
                if (text.isBlank()) {
                    scheduleNextCycle(800L)
                } else {
                    svcScope.launch {
                        val cfg = runCatching { auraApp.preferences.configFlow.first() }.getOrNull()
                        if (cfg != null) speak(cfg, runCommand(cfg, text, Speaker.UNVERIFIED, ""))
                        mainHandler.post { scheduleNextCycle(3000L) }
                    }
                }
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        runCatching { recognizer.startListening(intent) }.onFailure {
            finish()
            scheduleNextCycle(1500L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(restartRunnable)
        stopWakeCycle()
        stopAudioPipeline()
        runCatching { commandRecognizer?.destroy() }
        runCatching { tts?.shutdown() }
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
