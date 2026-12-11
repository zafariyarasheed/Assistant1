package com.aura.launcher.ui.components

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.aura.launcher.control.DeviceAction
import com.aura.launcher.model.AuraConfig
import org.json.JSONObject

/**
 * Embeds the HTML5 Cyber HUD inside the launcher with a bidirectional JavaScript-to-Native bridge.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebHudView(
    config: AuraConfig,
    batteryPercent: Int,
    onRunCommand: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onSpeak: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                webViewClient = WebViewClient()
                webChromeClient = WebChromeClient()
                addJavascriptInterface(
                    AuraJsBridge(ctx, config, batteryPercent, onRunCommand, onOpenUrl, onSpeak),
                    "AuraNative"
                )
                loadUrl("file:///android_asset/aura_hud.html")
            }
        }
    )
}

private class AuraJsBridge(
    private val context: Context,
    private val config: AuraConfig,
    private val batteryPercent: Int,
    private val onRunCommand: (String) -> Unit,
    private val onOpenUrl: (String) -> Unit,
    private val onSpeak: (String) -> Unit
) {
    @JavascriptInterface
    fun runCommand(cmd: String) {
        onRunCommand(cmd)
    }

    @JavascriptInterface
    fun openUrl(url: String) {
        onOpenUrl(url)
    }

    @JavascriptInterface
    fun speak(text: String) {
        onSpeak(text)
    }

    @JavascriptInterface
    fun getTelemetryJson(): String {
        val am = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val freeMb = memInfo.availMem / (1024 * 1024)
        val engines = buildList {
            if (config.enableStandardControl) add("STD")
            if (config.enableShizukuControl) add("SHZ")
            if (config.enableRootControl) add("ROOT")
        }.joinToString("+").ifEmpty { "OFF" }

        return JSONObject().apply {
            put("userName", config.userName)
            put("assistantName", config.assistantName)
            put("battery", batteryPercent)
            put("ramFree", "${freeMb} MB")
            put("engines", engines)
        }.toString()
    }
}
