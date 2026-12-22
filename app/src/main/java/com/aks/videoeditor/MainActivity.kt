package com.aks.videoeditor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var mediaServer: LocalMediaServer
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastCustomFontPath: String = ""
    private var isImmersiveFullscreen: Boolean = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            Thread {
                val id = mediaServer.registerUri(uri)
                val streamUrl = mediaServer.getUrlForId(id)
                val name = mediaServer.getFileName(uri)
                val sizeBytes = mediaServer.getFileSize(uri)
                val thumbDataUrl = extractVideoThumbDataUrl(uri)
                val payload = JSONObject().apply {
                    put("mediaId", id)
                    put("uri", uri.toString())
                    put("streamUrl", streamUrl)
                    put("name", name)
                    put("sizeBytes", sizeBytes)
                    put("thumbDataUrl", thumbDataUrl)
                }
                evalJs("window.onNativeVideoPicked && window.onNativeVideoPicked(${JSONObject.quote(payload.toString())});")
            }.start()
        }
    }

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            val id = mediaServer.registerUri(uri)
            val streamUrl = mediaServer.getUrlForId(id)
            val name = mediaServer.getFileName(uri)
            val payload = JSONObject().apply {
                put("uri", uri.toString())
                put("streamUrl", streamUrl)
                put("name", name)
            }
            evalJs("window.onNativeAudioPicked && window.onNativeAudioPicked(${JSONObject.quote(payload.toString())});")
        }
    }

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    private fun extractVideoThumbDataUrl(uri: Uri): String {
        val mmr = MediaMetadataRetriever()
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                mmr.setDataSource(pfd.fileDescriptor)
                val bmp = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: mmr.getFrameAtTime(0L)
                if (bmp != null) {
                    val targetW = 240
                    val ratio = targetW.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
                    val targetH = (bmp.height * ratio).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos)
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                    "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                } else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRuntimePermissions()

        mediaServer = LocalMediaServer(applicationContext)
        mediaServer.start()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (ExportForegroundService.isExporting) {
                        sendExportEvent(
                            ExportForegroundService.currentProgress,
                            ExportForegroundService.currentStatus,
                            false, null, null, null
                        )
                        if (intent?.getBooleanExtra(ExportForegroundService.EXTRA_PROMPT_CANCEL, false) == true) {
                            intent.removeExtra(ExportForegroundService.EXTRA_PROMPT_CANCEL)
                            evalJs("window.askCancelExport && window.askCancelExport();")
                        }
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                        }
                        val acc = fileChooserParams?.acceptTypes?.joinToString(",") ?: ""
                        if (!acc.contains("image/")) {
                            intent.type = "*/*"
                            intent.removeExtra(Intent.EXTRA_MIME_TYPES)
                        }
                        webFileChooserLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            addView(webView)
        }
        setContentView(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, ins ->
            if (isImmersiveFullscreen) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            ins
        }

        webView.loadUrl("file:///android_asset/index.html")

        ExportForegroundService.progressCallback = { pct, status, done, error, savedPath, sizeMb ->
            runOnUiThread {
                sendExportEvent(pct, status, done, error, savedPath, sizeMb)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.onAndroidBack && window.onAndroidBack();")
            }
        })
    }

    private fun applyFullscreenChrome(enable: Boolean, landscape: Boolean) {
        isImmersiveFullscreen = enable
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enable) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            rootLayout.setPadding(0, 0, 0, 0)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ViewCompat.requestApplyInsets(rootLayout)
        }
    }

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun sendExportEvent(
        pct: Int,
        status: String,
        done: Boolean,
        error: String?,
        savedPath: String?,
        sizeMb: String?
    ) {
        val obj = JSONObject().apply {
            put("pct", pct)
            put("status", status)
            put("done", done)
            put("error", error ?: JSONObject.NULL)
            put("savedPath", savedPath ?: JSONObject.NULL)
            put("sizeMb", sizeMb ?: JSONObject.NULL)
        }
        evalJs("window.onNativeExportEvent && window.onNativeExportEvent(${JSONObject.quote(obj.toString())});")
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(ExportForegroundService.EXTRA_PROMPT_CANCEL, false) && ExportForegroundService.isExporting) {
            intent.removeExtra(ExportForegroundService.EXTRA_PROMPT_CANCEL)
            evalJs("window.askCancelExport && window.askCancelExport();")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ExportForegroundService.progressCallback = null
        mediaServer.stop()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun resolveMediaUrl(uriStr: String): String {
            return try {
                if (uriStr.isBlank()) return ""
                val uri = Uri.parse(uriStr)
                if (!mediaServer.isUriReadable(uri)) return ""
                val id = mediaServer.registerUri(uri)
                mediaServer.getUrlForId(id)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun pickVideo() {
            runOnUiThread {
                pickVideoLauncher.launch(arrayOf("video/*"))
            }
        }

        @JavascriptInterface
        fun pickAudio() {
            runOnUiThread {
                pickAudioLauncher.launch(arrayOf("audio/*"))
            }
        }

        @JavascriptInterface
        fun setFullscreenMode(enable: Boolean, landscape: Boolean) {
            runOnUiThread {
                applyFullscreenChrome(enable, landscape)
            }
        }

        @JavascriptInterface
        fun saveCustomFont(fileName: String, base64Data: String): String {
            return try {
                val fontsDir = File(filesDir, "fonts").apply { mkdirs() }
                val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val out = File(fontsDir, safeName)
                val pure = if (base64Data.contains(",")) base64Data.substringAfter(",") else base64Data
                val bytes = Base64.decode(pure, Base64.DEFAULT)
                out.writeBytes(bytes)
                lastCustomFontPath = out.absolutePath
                out.absolutePath
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun listSavedFonts(): String {
            return try {
                val fontsDir = File(filesDir, "fonts").apply { mkdirs() }
                val arr = org.json.JSONArray()
                val files = fontsDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
                for (f in files) {
                    if (f.isFile && (f.name.endsWith(".ttf", true) || f.name.endsWith(".otf", true))) {
                        val o = JSONObject().apply {
                            put("name", f.name)
                            put("path", f.absolutePath)
                        }
                        arr.put(o)
                    }
                }
                arr.toString()
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun getFontBase64(path: String): String {
            return try {
                val f = File(path)
                if (!f.exists()) return ""
                Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun deleteSavedFont(path: String): Boolean {
            return try {
                val f = File(path)
                if (f.exists()) f.delete() else false
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun startNativeExport(configJson: String) {
            runOnUiThread {
                requestRuntimePermissions()
                try {
                    val obj = JSONObject(configJson)
                    if (obj.optString("customFontPath").isEmpty() && lastCustomFontPath.isNotEmpty()) {
                        obj.put("customFontPath", lastCustomFontPath)
                    }
                    val cfgFile = File(cacheDir, "export_job_${System.currentTimeMillis()}.json")
                    cfgFile.writeText(obj.toString(), Charsets.UTF_8)

                    val intent = Intent(this@MainActivity, ExportForegroundService::class.java).apply {
                        action = ExportForegroundService.ACTION_START
                        putExtra(ExportForegroundService.EXTRA_CONFIG_PATH, cfgFile.absolutePath)
                    }
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                } catch (e: Exception) {
                    sendExportEvent(0, e.localizedMessage ?: "Failed to start export", true, e.localizedMessage, null, null)
                }
            }
        }

        @JavascriptInterface
        fun cancelNativeExport() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, ExportForegroundService::class.java).apply {
                    action = ExportForegroundService.ACTION_CANCEL
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun minimizeApp() {
            runOnUiThread { moveTaskToBack(true) }
        }
    }
}
