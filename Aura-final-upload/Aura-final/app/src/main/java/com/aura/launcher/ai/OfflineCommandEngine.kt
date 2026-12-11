package com.aura.launcher.ai

import com.aura.launcher.control.ControlRouter
import com.aura.launcher.control.DeviceAction
import com.aura.launcher.model.AuraConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BrainResponse(
    val replyText: String,
    val actionTrace: List<String> = emptyList()
)

/**
 * Offline Hinglish + English natural-language command engine.
 * Works instantaneously with zero API key, and serves as a reliable fallback for Cloud LLMs.
 */
class OfflineCommandEngine(
    private val controlRouter: ControlRouter,
    private val webResearchTool: WebResearchTool
) {

    private fun parseTimerSeconds(lower: String): Int? {
        if (!(lower.contains("yaad") || lower.contains("remind") || lower.contains("timer"))) return null
        val m = Regex("""(\d+)\s*(second|sec|minute|min|mins|ghante|ghanta|hours|hour|hr)""").find(lower) ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        return when (m.groupValues[2]) {
            "second", "sec" -> n
            "minute", "min", "mins" -> n * 60
            else -> n * 3600
        }
    }

    suspend fun handle(input: String, config: AuraConfig): BrainResponse {
        val raw = input.trim()
        val lower = raw.lowercase()
        val trace = mutableListOf<String>()

        // 1. Greetings & Identity
        if (lower in listOf("hi", "hello", "hey", "namaste", "salam", "assalamualaikum", "aura")) {
            return BrainResponse(
                "Ji ${config.userName}! Main ${config.assistantName} hoon. Boliye, call karna hai, app kholna hai, ya internet se kuch pata karna hai?"
            )
        }

        if (lower.contains("time kya") || lower.contains("what time") || lower == "time") {
            val timeStr = SimpleDateFormat("hh:mm a, EEEE dd MMM", Locale.getDefault()).format(Date())
            return BrainResponse("${config.userName}, abhi $timeStr ho rahe hain.")
        }

        // 1b. Reminder / timer works offline too: "30 minute baad dawai yaad dilana", "5 min timer"
        parseTimerSeconds(lower)?.let { secs ->
            val res = controlRouter.execute(DeviceAction.SetTimer(secs, raw.take(40)), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 2. Call contact / phone number (Hinglish & English patterns)
        extractCallTarget(raw)?.let { target ->
            val res = controlRouter.execute(DeviceAction.CallContact(target), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 3. WhatsApp message
        extractWhatsApp(raw)?.let { (contact, msg) ->
            val res = controlRouter.execute(DeviceAction.SendWhatsApp(contact, msg), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 4. Flashlight / Torch
        if (lower.contains("torch") || lower.contains("flashlight") || lower.contains("flash light")) {
            val enable = when {
                lower.contains("off") || lower.contains("band") || lower.contains("bujha") -> false
                lower.contains("on") || lower.contains("jala") || lower.contains("chalu") -> true
                else -> null
            }
            val res = controlRouter.execute(DeviceAction.ToggleFlashlight(enable), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 5. Wi-Fi & Bluetooth
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            val enable = !(lower.contains("off") || lower.contains("band"))
            val res = controlRouter.execute(DeviceAction.ToggleWifi(enable), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }
        if (lower.contains("bluetooth")) {
            val enable = !(lower.contains("off") || lower.contains("band"))
            val res = controlRouter.execute(DeviceAction.ToggleBluetooth(enable), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 6. Volume control
        if (lower.contains("volume") || lower.contains("awaaz") || lower.contains("awaz")) {
            val dir = when {
                lower.contains("mute") || lower.contains("silent") || lower.contains("band") -> "mute"
                lower.contains("max") || lower.contains("full") -> "max"
                lower.contains("down") || lower.contains("kam") || lower.contains("low") -> "down"
                else -> "up"
            }
            val res = controlRouter.execute(DeviceAction.SetVolume(dir), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 7. YouTube play / search
        extractYouTubeQuery(raw)?.let { query ->
            val res = controlRouter.execute(DeviceAction.PlayYouTube(query), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 8. Alarm
        extractAlarm(lower)?.let { (h, m) ->
            val res = controlRouter.execute(DeviceAction.SetAlarm(h, m), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 9. Notifications & Screen reader
        if (lower.contains("notification") || lower.contains("notifications")) {
            val res = controlRouter.execute(DeviceAction.ReadNotifications, config)
            trace.add("[${res.engineUsed}] ${res.message}")
            val reply = if (!res.data.isNullOrBlank()) "${res.message}\n\n${res.data}" else res.message
            return BrainResponse(reply, trace)
        }
        if (lower.contains("screen padh") || lower.contains("read screen") || lower.contains("screen par kya")) {
            val res = controlRouter.execute(DeviceAction.ReadScreen, config)
            trace.add("[${res.engineUsed}] ${res.message}")
            val reply = if (!res.data.isNullOrBlank()) "${res.message}\n\n${res.data}" else res.message
            return BrainResponse(reply, trace)
        }

        // 10. System navigation & Accessibility UI actions
        when {
            lower.contains("lock my phone") ||
                lower.contains("lock phone") ||
                lower.contains("phone lock") ||
                lower.contains("mobile lock") ||
                lower.contains("lock screen") ||
                lower.contains("screen lock") ||
                lower.contains("phone band") ||
                lower.contains("screen band") ||
                lower.contains("taala lagao") ||
                lower == "lock" -> {
                val res = controlRouter.execute(DeviceAction.SystemAction("lock"), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower == "back" || lower.contains("back jao") || lower.contains("peeche") -> {
                val res = controlRouter.execute(DeviceAction.SystemAction("back"), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower == "home" || lower.contains("home jao") -> {
                val res = controlRouter.execute(DeviceAction.SystemAction("home"), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.contains("screenshot") -> {
                val res = controlRouter.execute(DeviceAction.SystemAction("screenshot"), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.contains("scroll down") || lower.contains("niche scroll") -> {
                val res = controlRouter.execute(DeviceAction.Scroll(down = true), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.contains("scroll up") || lower.contains("upar scroll") -> {
                val res = controlRouter.execute(DeviceAction.Scroll(down = false), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.startsWith("tap ") || lower.startsWith("click ") -> {
                val target = raw.substringAfter(" ").trim()
                val res = controlRouter.execute(DeviceAction.TapText(target), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.startsWith("type ") || lower.startsWith("likho ") -> {
                val txt = raw.substringAfter(" ").trim()
                val res = controlRouter.execute(DeviceAction.TypeText(txt), config)
                return BrainResponse(res.message, listOf("[${res.engineUsed}] ${res.message}"))
            }
            lower.startsWith("shell ") || lower.startsWith("cmd ") -> {
                val cmd = raw.substringAfter(" ").trim()
                val res = controlRouter.execute(DeviceAction.RunShell(cmd), config)
                val reply = if (!res.data.isNullOrBlank()) "${res.message}\n${res.data}" else res.message
                return BrainResponse(reply, listOf("[${res.engineUsed}] ${res.message}"))
            }
        }

        // 11. Open App ("open instagram", "whatsapp kholo", "chrome chalao")
        extractAppToOpen(raw)?.let { appName ->
            val res = controlRouter.execute(DeviceAction.OpenApp(appName), config)
            trace.add("[${res.engineUsed}] ${res.message}")
            return BrainResponse(res.message, trace)
        }

        // 12. Internet search / question fallback
        val searchQuery = raw
            .replace(Regex("(?i)(internet se|google par|google se|search karo|batao|search|kya hai)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { raw }

        trace.add("[Web] Searching internet for: $searchQuery")
        val webResult = webResearchTool.search(searchQuery)

        if (lower.contains("google par") || lower.startsWith("open google")) {
            controlRouter.execute(DeviceAction.SearchWebIntent(searchQuery), config)
        }

        return BrainResponse(
            replyText = "Internet se yeh mila (${config.userName}):\n\n$webResult",
            actionTrace = trace
        )
    }

    private fun extractCallTarget(raw: String): String? {
        val lower = raw.lowercase()
        val hasCallKeyword = listOf("call", "phone lagao", "dial", "ring").any { lower.contains(it) }
        if (!hasCallKeyword) return null

        // "bhai ko call karo", "call bhai", "mummy ko phone lagao"
        val cleaned = raw
            .replace(Regex("(?i)\\b(please|plz|zara|abhi|karo|kardo|kar|do|lagao|laga|ring|dial|call|phone|ko|to|the)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.ifBlank { null }
    }

    private fun extractWhatsApp(raw: String): Pair<String, String>? {
        val lower = raw.lowercase()
        if (!lower.contains("whatsapp")) return null

        // Pattern: "whatsapp par bhai ko message bhejo hello" or "whatsapp ali hi there"
        val afterWa = raw.replace(Regex("(?i).*whatsapp\\s*(par|pe|on|to)?\\s*"), "").trim()
        val splitKeywords = listOf("message bhejo", "msg bhejo", "bhejo", "send", "message", "msg", "ko bolna", "ko likho")
        for (kw in splitKeywords) {
            val idx = afterWa.lowercase().indexOf(kw)
            if (idx > 0) {
                val contact = afterWa.substring(0, idx)
                    .replace(Regex("(?i)\\b(ko|to)\\b"), "")
                    .trim()
                val msg = afterWa.substring(idx + kw.length).trim()
                if (contact.isNotEmpty()) return contact to msg.ifEmpty { "Hi" }
            }
        }
        return null
    }

    private fun extractYouTubeQuery(raw: String): String? {
        val lower = raw.lowercase()
        if (!lower.contains("youtube") && !lower.contains("yt ")) return null
        if (lower.trim() in listOf("open youtube", "youtube", "youtube kholo")) return null
        val q = raw
            .replace(Regex("(?i)\\b(youtube|yt|par|pe|on|play|chalao|search|karo|video|song|open)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return q.ifBlank { null }
    }

    private fun extractAlarm(lower: String): Pair<Int, Int>? {
        if (!lower.contains("alarm")) return null
        val match = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: 0
        val ampm = match.groupValues[3]
        if (ampm == "pm" && hour < 12) hour += 12
        if (ampm == "am" && hour == 12) hour = 0
        if (lower.contains("shaam") || lower.contains("raat")) {
            if (hour < 12) hour += 12
        }
        return hour to minute
    }

    private fun extractAppToOpen(raw: String): String? {
        val lower = raw.lowercase()
        val hasOpen = listOf("open ", "launch ", "start ", "kholo", "chalao", "khol do").any { lower.contains(it) }
        if (!hasOpen) return null
        val app = raw
            .replace(Regex("(?i)\\b(open|launch|start|app|kholo|chalao|khol|do|karo|please)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return app.ifBlank { null }
    }
}
