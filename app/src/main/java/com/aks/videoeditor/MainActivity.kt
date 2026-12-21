package com.aks.videoeditor

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var mediaServer: LocalMediaServer
    private lateinit var projectsRoot: File
    private lateinit var fontsRoot: File
    private var isFullscreen = false

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            Thread {
                val info = inspectVideoAndThumb(uri)
                evalJs("window.onNativeVideoPicked && window.onNativeVideoPicked(${JSONObject.quote(info.toString())});")
            }.start()
        }
    }

    private val pickSrtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            Thread {
                try {
                    val txt = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
                    val obj = JSONObject().put("ok", true).put("text", txt)
                    evalJs("window.onNativeSrtPicked && window.onNativeSrtPicked(${JSONObject.quote(obj.toString())});")
                } catch (e: Exception) {
                    val obj = JSONObject().put("ok", false).put("error", e.localizedMessage ?: "SRT error")
                    evalJs("window.onNativeSrtPicked && window.onNativeSrtPicked(${JSONObject.quote(obj.toString())});")
                }
            }.start()
        }
    }

    private val pickFontLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            Thread {
                try {
                    val name = getDisplayName(uri).replace(Regex("""[^a-zA-Z0-9._\-]"""), "_")
                    val finalName = if (name.endsWith(".ttf", true) || name.endsWith(".otf", true)) name else "$name.ttf"
                    val dest = File(fontsRoot, finalName)
                    contentResolver.openInputStream(uri)?.use { ins ->
                        FileOutputStream(dest).use { fos -> ins.copyTo(fos) }
                    }
                    val obj = JSONObject().put("ok", true).put("fileName", finalName).put("label", finalName.substringBeforeLast("."))
                    evalJs("window.onNativeFontAdded && window.onNativeFontAdded(${JSONObject.quote(obj.toString())});")
                } catch (e: Exception) {
                    val obj = JSONObject().put("ok", false).put("error", e.localizedMessage ?: "Font error")
                    evalJs("window.onNativeFontAdded && window.onNativeFontAdded(${JSONObject.quote(obj.toString())});")
                }
            }.start()
        }
    }

    private val pickLogoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            evalJs("window.onNativeLogoPicked && window.onNativeLogoPicked(${JSONObject.quote(uri.toString())});")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        projectsRoot = File(filesDir, "aks_editor_projects").apply { mkdirs() }
        fontsRoot = File(filesDir, "aks_editor_fonts").apply { mkdirs() }

        mediaServer = LocalMediaServer(applicationContext, projectsRoot, fontsRoot)
        mediaServer.start()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            addJavascriptInterface(EditorBridge(), "EditorBridge")
            webViewClient = WebViewClient()
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            addView(webView)
        }
        setContentView(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, ins ->
            if (isFullscreen) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            ins
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.onAndroidBack && window.onAndroidBack();")
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun getDisplayName(uri: Uri): String {
        var name = "File_${System.currentTimeMillis() % 10000}"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) name = c.getString(idx) ?: name
            }
        } catch (_: Exception) {}
        return name
    }

    private fun inspectVideoAndThumb(uri: Uri): JSONObject {
        val name = getDisplayName(uri)
        var size = 0L
        var durMs = 0L
        var width = 1280
        var height = 720
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst() && sIdx >= 0) size = c.getLong(sIdx)
            }
        } catch (_: Exception) {}

        val projId = "edit_${System.currentTimeMillis()}"
        val projDir = File(projectsRoot, projId).apply { mkdirs() }
        var hasThumb = false

        val mmr = MediaMetadataRetriever()
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                mmr.setDataSource(pfd.fileDescriptor)
                durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
                height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
                val bmp = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: mmr.getFrameAtTime(0L)
                if (bmp != null) {
                    val ratio = 360f / bmp.width.coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(bmp, 360, (bmp.height * ratio).toInt().coerceAtLeast(1), true)
                    FileOutputStream(File(projDir, "thumb.jpg")).use { fos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                    }
                    hasThumb = true
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                }
            }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        return JSONObject().apply {
            put("projectId", projId)
            put("uri", uri.toString())
            put("name", name)
            put("sizeBytes", size)
            put("durationMs", durMs)
            put("width", width)
            put("height", height)
            put("hasThumb", hasThumb)
        }
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaServer.stop()
    }

    inner class EditorBridge {
        @JavascriptInterface
        fun getServerPort(): Int = mediaServer.port

        @JavascriptInterface
        fun pickVideo() {
            runOnUiThread { pickVideoLauncher.launch(arrayOf("video/*")) }
        }

        @JavascriptInterface
        fun pickSrt() {
            runOnUiThread { pickSrtLauncher.launch(arrayOf("*/*")) }
        }

        @JavascriptInterface
        fun pickFont() {
            runOnUiThread { pickFontLauncher.launch(arrayOf("*/*")) }
        }

        @JavascriptInterface
        fun pickLogo() {
            runOnUiThread { pickLogoLauncher.launch(arrayOf("image/*")) }
        }

        @JavascriptInterface
        fun listCustomFonts(): String {
            val arr = JSONArray()
            fontsRoot.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { f ->
                arr.put(JSONObject().put("fileName", f.name).put("label", f.name.substringBeforeLast(".")))
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun saveProject(projectId: String, jsonStr: String): Boolean {
            return try {
                val dir = File(projectsRoot, projectId).apply { mkdirs() }
                val tmp = File(dir, "project.json.tmp")
                val dest = File(dir, "project.json")
                tmp.writeText(jsonStr, Charsets.UTF_8)
                tmp.renameTo(dest)
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun listProjects(): String {
            val list = ArrayList<JSONObject>()
            projectsRoot.listFiles()?.filter { it.isDirectory }?.forEach { d ->
                val f = File(d, "project.json")
                if (f.exists()) {
                    try { list.add(JSONObject(f.readText(Charsets.UTF_8))) } catch (_: Exception) {}
                }
            }
            list.sortByDescending { it.optLong("updatedAt", 0L) }
            val arr = JSONArray()
            for (p in list) arr.put(p)
            return arr.toString()
        }

        @JavascriptInterface
        fun deleteProject(projectId: String): Boolean {
            val dir = File(projectsRoot, projectId)
            return if (dir.exists()) dir.deleteRecursively() else false
        }

        @JavascriptInterface
        fun setFullscreen(enable: Boolean) {
            runOnUiThread {
                isFullscreen = enable
                val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                if (enable) {
                    ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                    rootLayout.setPadding(0, 0, 0, 0)
                } else {
                    ctrl.show(WindowInsetsCompat.Type.systemBars())
                    ViewCompat.requestApplyInsets(rootLayout)
                }
            }
        }

        @JavascriptInterface
        fun saveExportBase64(base64Data: String, fileName: String) {
            Thread {
                try {
                    val bytes = Base64.decode(base64Data.substringAfter(","), Base64.DEFAULT)
                    val mime = if (fileName.endsWith(".mp4", true)) "video/mp4" else "video/webm"
                    val path = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                            put(MediaStore.Video.Media.MIME_TYPE, mime)
                            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/AKS_Editor")
                            put(MediaStore.Video.Media.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            values.clear()
                            values.put(MediaStore.Video.Media.IS_PENDING, 0)
                            contentResolver.update(uri, values, null, null)
                            "Movies/AKS_Editor/$fileName"
                        } else throw IllegalStateException("MediaStore error")
                    } else {
                        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "AKS_Editor").apply { mkdirs() }
                        val dest = File(dir, fileName)
                        dest.writeBytes(bytes)
                        "Movies/AKS_Editor/$fileName"
                    }
                    evalJs("window.onExportSaved && window.onExportSaved(true, ${JSONObject.quote(path)});")
                } catch (e: Exception) {
                    evalJs("window.onExportSaved && window.onExportSaved(false, ${JSONObject.quote(e.localizedMessage ?: "Export error")});")
                }
            }.start()
        }

        @JavascriptInterface
        fun minimizeApp() {
            runOnUiThread { moveTaskToBack(true) }
        }
    }
}
