package com.aks.videoeditor

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.*
import androidx.media3.transformer.*
import com.google.common.collect.ImmutableList
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ExportForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "aks_video_export_channel"
        const val DONE_CHANNEL_ID = "aks_video_export_done_v2"
        const val NOTIF_ID = 7701
        const val NOTIF_COMPLETE_ID = 7702
        const val ACTION_START = "com.aks.videoeditor.ACTION_START_EXPORT"
        const val ACTION_CANCEL = "com.aks.videoeditor.ACTION_CANCEL_EXPORT"
        const val EXTRA_CONFIG_PATH = "config_path"
        const val EXTRA_PROMPT_CANCEL = "prompt_cancel_export"

        @Volatile
        var isExporting = false
        @Volatile
        var currentProgress = 0
        @Volatile
        var currentStatus = ""

        var progressCallback: ((pct: Int, status: String, done: Boolean, error: String?, savedPath: String?, sizeMb: String?) -> Unit)? = null
    }

    private var transformer: Transformer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tempOutputFile: File? = null
    private var startTimeMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelExport()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cfgPath = intent.getStringExtra(EXTRA_CONFIG_PATH)
                if (cfgPath != null) {
                    startForegroundCompat(0, "AKS Hardware GPU Engine ပြင်ဆင်နေပါသည်...")
                    startExportFromConfig(cfgPath)
                } else {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(pct: Int, text: String) {
        val notif = buildProgressNotification(pct, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AKSVideoEditor::ExportWakeLock")
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    @OptIn(UnstableApi::class)
    private fun startExportFromConfig(configPath: String) {
        try {
            val cfgFile = File(configPath)
            val cfg = JSONObject(cfgFile.readText(Charsets.UTF_8))

            val videoUriStr = cfg.getString("videoUri")
            val videoUri = Uri.parse(videoUriStr)
            val outW = cfg.optInt("outW", 1280).let { if (it % 2 != 0) it + 1 else it }
            val outH = cfg.optInt("outH", 720).let { if (it % 2 != 0) it + 1 else it }
            val fps = cfg.optInt("fps", 30)
            val bitrateMbps = cfg.optDouble("bitrateMbps", 8.0)
            val bitrateBps = (bitrateMbps * 1_000_000.0).toInt().coerceAtLeast(300_000)
            val mirror = cfg.optBoolean("mirror", false)
            val cropL = cfg.optDouble("cropL", 0.0).toFloat().coerceIn(0f, 0.94f)
            val cropT = cfg.optDouble("cropT", 0.0).toFloat().coerceIn(0f, 0.94f)
            val cropR = cfg.optDouble("cropR", 1.0).toFloat().coerceIn(cropL + 0.05f, 1f)
            val cropB = cfg.optDouble("cropB", 1.0).toFloat().coerceIn(cropT + 0.05f, 1f)
            val hasCrop = (cropL > 0.002f || cropT > 0.002f || cropR < 0.998f || cropB < 0.998f)
            val speed = cfg.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 4.0f)
            val muteOriginal = cfg.optBoolean("muteOriginal", false)
            val brightness = cfg.optInt("brightness", 100)
            val contrast = cfg.optInt("contrast", 100)
            val saturate = cfg.optInt("saturate", 100)
            // rangeStartSec & rangeEndSec are in EDITED TIMELINE seconds (0 .. totalEditedDuration)
            val rangeStartSec = cfg.optDouble("rangeStart", 0.0).coerceAtLeast(0.0)
            val rangeEndSec = cfg.optDouble("rangeEnd", 0.0)
            val customFontPath = cfg.optString("customFontPath", "")
            val bgBlurOn = cfg.optBoolean("bgBlurOn", false)
            val bgBlurPx = cfg.optDouble("bgBlurPx", 18.0).toFloat()
            val bgmUriStr = cfg.optString("bgmUri", "")

            val clipsArr = cfg.optJSONArray("clips")
            val texts = AksCanvasOverlay.parseTextItems(cfg.optJSONArray("texts"))
            val visuals = AksCanvasOverlay.parseVisualItems(cfg.optJSONArray("visuals"))

            val outDir = File(cacheDir, "aks_exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(outDir, "AKS_Video_$stamp.mp4")
            tempOutputFile = outFile

            // Map edited timeline range [rangeStartSec, rangeEndSec] onto each remaining clip's source range
            val editedClips = ArrayList<EditedMediaItem>()
            val clipRanges = ArrayList<Pair<Long, Long>>()

            if (clipsArr != null && clipsArr.length() > 0) {
                var tlCursor = 0.0
                for (i in 0 until clipsArr.length()) {
                    val c = clipsArr.getJSONObject(i)
                    val cs = c.optDouble("srcStart", 0.0)
                    val ce = c.optDouble("srcEnd", 0.0)
                    val dur = (ce - cs).coerceAtLeast(0.0)
                    val tlClipStart = tlCursor
                    val tlClipEnd = tlCursor + dur
                    tlCursor = tlClipEnd

                    val ovStart = maxOf(tlClipStart, rangeStartSec)
                    val ovEnd = if (rangeEndSec > rangeStartSec) minOf(tlClipEnd, rangeEndSec) else tlClipEnd
                    if (ovEnd - ovStart > 0.05) {
                        val sSrc = cs + (ovStart - tlClipStart)
                        val eSrc = cs + (ovEnd - tlClipStart)
                        clipRanges.add(Pair((sSrc * 1000.0).toLong(), (eSrc * 1000.0).toLong()))
                    }
                }
            }
            if (clipRanges.isEmpty()) {
                val sMs = (rangeStartSec * 1000.0).toLong().coerceAtLeast(0L)
                val eMs = if (rangeEndSec > rangeStartSec) (rangeEndSec * 1000.0).toLong() else C.TIME_END_OF_SOURCE
                clipRanges.add(Pair(sMs, eMs))
            }

            for ((sMs, eMs) in clipRanges) {
                val clipBuilder = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(sMs)
                if (eMs != C.TIME_END_OF_SOURCE && eMs > sMs) {
                    clipBuilder.setEndPositionMs(eMs)
                }
                val mi = MediaItem.Builder()
                    .setUri(videoUri)
                    .setClippingConfiguration(clipBuilder.build())
                    .build()

                val itemAudioProcs = ArrayList<AudioProcessor>()
                val itemVideoEffects = ArrayList<Effect>()

                if (kotlin.math.abs(speed - 1.0f) > 0.02f) {
                    val sp = object : SpeedProvider {
                        override fun getSpeed(timeUs: Long): Float = speed
                        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
                    }
                    val speedPair = Effects.createExperimentalSpeedChangingEffect(sp)
                    itemAudioProcs.add(speedPair.first)
                    itemVideoEffects.add(speedPair.second)
                }

                val emi = EditedMediaItem.Builder(mi)
                    .setRemoveAudio(muteOriginal)
                    .setEffects(Effects(itemAudioProcs, itemVideoEffects))
                    .build()
                editedClips.add(emi)
            }

            val compVideoEffects = ArrayList<Effect>()

            if (mirror) {
                compVideoEffects.add(
                    ScaleAndRotateTransformation.Builder()
                        .setScale(-1f, 1f)
                        .build()
                )
            }

            if (hasCrop) {
                val ndcLeft = (-1f + 2f * cropL).coerceIn(-1f, 0.92f)
                val ndcRight = (-1f + 2f * cropR).coerceIn(ndcLeft + 0.06f, 1f)
                val ndcBottom = (1f - 2f * cropB).coerceIn(-1f, 0.92f)
                val ndcTop = (1f - 2f * cropT).coerceIn(ndcBottom + 0.06f, 1f)
                compVideoEffects.add(Crop(ndcLeft, ndcRight, ndcBottom, ndcTop))
            }

            if (contrast != 100) {
                val cVal = ((contrast - 100) / 100f).coerceIn(-0.85f, 0.85f)
                compVideoEffects.add(Contrast(cVal))
            }
            if (brightness != 100 || saturate != 100) {
                val bDelta = ((brightness - 100) * 0.5f).coerceIn(-60f, 60f)
                val sDelta = ((saturate - 100) * 0.8f).coerceIn(-100f, 100f)
                compVideoEffects.add(
                    HslAdjustment.Builder()
                        .adjustLightness(bDelta)
                        .adjustSaturation(sDelta)
                        .build()
                )
            }

            if (bgBlurOn) {
                compVideoEffects.add(CanvasBlurBgEffect(outW, outH, bgBlurPx))
            } else {
                compVideoEffects.add(
                    androidx.media3.effect.Presentation.createForWidthAndHeight(
                        outW,
                        outH,
                        androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT
                    )
                )
            }

            if (editedClips.size == 1 && fps in 15..60) {
                compVideoEffects.add(FrameDropEffect.createDefaultFrameDropEffect(fps.toFloat()))
            }

            if (texts.isNotEmpty() || visuals.isNotEmpty()) {
                val overlay = AksCanvasOverlay(
                    context = applicationContext,
                    outW = outW,
                    outH = outH,
                    exportStartSec = rangeStartSec,
                    speedFactor = speed.toDouble(),
                    textItems = texts,
                    visualItems = visuals,
                    customFontPath = customFontPath.ifEmpty { null }
                )
                compVideoEffects.add(OverlayEffect(ImmutableList.of<TextureOverlay>(overlay)))
            }

            val sequences = ArrayList<EditedMediaItemSequence>()
            sequences.add(EditedMediaItemSequence(editedClips))

            if (bgmUriStr.isNotEmpty()) {
                try {
                    val bgmItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.parse(bgmUriStr)))
                        .setRemoveVideo(true)
                        .build()
                    sequences.add(EditedMediaItemSequence(listOf(bgmItem)))
                } catch (_: Exception) {}
            }

            val composition = Composition.Builder(sequences)
                .setEffects(Effects(emptyList(), compVideoEffects))
                .build()

            val encoderFactory = DefaultEncoderFactory.Builder(applicationContext)
                .setEnableFallback(true)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder()
                        .setBitrate(bitrateBps)
                        .build()
                )
                .build()

            acquireWakeLock()
            isExporting = true
            currentProgress = 0
            startTimeMs = System.currentTimeMillis()

            val tf = Transformer.Builder(applicationContext)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        stopProgressPolling()
                        val savedResult = saveToGallery(outFile)
                        val sizeMb = String.format(Locale.US, "%.2f MB", outFile.length() / (1024.0 * 1024.0))
                        try { outFile.delete() } catch (_: Exception) {}
                        try { cfgFile.delete() } catch (_: Exception) {}

                        isExporting = false
                        currentProgress = 100
                        currentStatus = "Gallery ထဲသို့ သိမ်းပြီးပါပြီ ($sizeMb)"
                        releaseWakeLock()
                        playExportCompleteAlert()
                        showCompleteNotification(savedResult.first, savedResult.second, sizeMb)
                        progressCallback?.invoke(100, currentStatus, true, null, savedResult.first, sizeMb)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        stopProgressPolling()
                        try { outFile.delete() } catch (_: Exception) {}
                        isExporting = false
                        val msg = exportException.localizedMessage ?: "Export error occurred"
                        currentStatus = "Error: $msg"
                        releaseWakeLock()
                        showErrorNotification(msg)
                        progressCallback?.invoke(currentProgress, currentStatus, true, msg, null, null)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                })
                .build()

            transformer = tf
            mainHandler.post {
                tf.start(composition, outFile.absolutePath)
                startProgressPolling(tf)
            }
        } catch (e: Exception) {
            isExporting = false
            releaseWakeLock()
            val msg = e.localizedMessage ?: "Export setup failed"
            showErrorNotification(msg)
            progressCallback?.invoke(0, msg, true, msg, null, null)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    @OptIn(UnstableApi::class)
    private fun startProgressPolling(tf: Transformer) {
        val holder = ProgressHolder()
        val r = object : Runnable {
            override fun run() {
                if (!isExporting) return
                val state = tf.getProgress(holder)
                val pct = if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    holder.progress.coerceIn(0, 99)
                } else {
                    currentProgress
                }
                currentProgress = pct

                val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000.0).coerceAtLeast(1.0)
                val etaText = if (pct >= 3) {
                    val remSec = ((elapsedSec / pct) * (100 - pct)).toInt()
                    val m = remSec / 60
                    val s = remSec % 60
                    " • ကျန်ချိန် ~${m}m ${s}s"
                } else ""

                val status = "GPU Export လုပ်နေသည်: ${pct}%$etaText"
                currentStatus = status
                updateProgressNotification(pct, status)
                progressCallback?.invoke(pct, status, false, null, null, null)
                mainHandler.postDelayed(this, 450)
            }
        }
        progressRunnable = r
        mainHandler.postDelayed(r, 400)
    }

    private fun stopProgressPolling() {
        progressRunnable?.let { mainHandler.removeCallbacks(it) }
        progressRunnable = null
    }

    @OptIn(UnstableApi::class)
    private fun cancelExport() {
        stopProgressPolling()
        try { transformer?.cancel() } catch (_: Exception) {}
        transformer = null
        try { tempOutputFile?.delete() } catch (_: Exception) {}
        isExporting = false
        currentProgress = 0
        currentStatus = "Cancelled"
        releaseWakeLock()
        progressCallback?.invoke(0, "Export ပယ်ဖျက်လိုက်ပါပြီ", true, "CANCELLED", null, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun saveToGallery(srcFile: File): Pair<String, Uri?> {
        val fileName = srcFile.name
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/AKS_Videos")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { os ->
                        FileInputStream(srcFile).use { fis ->
                            fis.copyTo(os, 65536)
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    Pair("Movies/AKS_Videos/$fileName", uri)
                } else {
                    Pair(srcFile.absolutePath, null)
                }
            } else {
                val moviesDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "AKS_Videos"
                ).apply { mkdirs() }
                val dest = File(moviesDir, fileName)
                srcFile.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(applicationContext, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                Pair("Movies/AKS_Videos/$fileName", Uri.fromFile(dest))
            }
        } catch (_: Exception) {
            Pair(srcFile.absolutePath, null)
        }
    }

    private fun playExportCompleteAlert() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            if (uri != null) {
                val ringtone = RingtoneManager.getRingtone(applicationContext, uri)
                if (ringtone != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ringtone.audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    }
                    ringtone.play()
                }
            } else {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
                tg.startTone(ToneGenerator.TONE_PROP_ACK, 380)
                mainHandler.postDelayed({ try { tg.release() } catch (_: Exception) {} }, 600)
            }
        } catch (_: Exception) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
                tg.startTone(ToneGenerator.TONE_PROP_ACK, 380)
                mainHandler.postDelayed({ try { tg.release() } catch (_: Exception) {} }, 600)
            } catch (_: Exception) {}
        }

        try {
            val pattern = longArrayOf(0, 220, 120, 260)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AKS Video Export Progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live percentage while exporting video in background"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val doneCh = NotificationChannel(
                DONE_CHANNEL_ID,
                "AKS Export Complete (Sound Alert)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Plays alert sound when video export reaches 100%"
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 220, 120, 260)
            }
            nm.createNotificationChannel(doneCh)
        }
    }

    private fun buildProgressNotification(pct: Int, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val askCancelIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_PROMPT_CANCEL, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aks)
            .setContentTitle("AKS Video Export ($pct%)")
            .setContentText(text)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", askCancelIntent)
            .build()
    }

    private fun updateProgressNotification(pct: Int, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildProgressNotification(pct, text))
    }

    private fun showCompleteNotification(savedPath: String, videoUri: Uri?, sizeMb: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = if (videoUri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(videoUri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(this, MainActivity::class.java)
        }
        val pi = PendingIntent.getActivity(
            this, 2, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val notif = NotificationCompat.Builder(this, DONE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aks)
            .setContentTitle("✅ Export 100% ပြီးဆုံးပါပြီ ($sizeMb)")
            .setContentText("Gallery ထဲသိမ်းပြီး: $savedPath")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSound(soundUri)
            .setVibrate(longArrayOf(0, 220, 120, 260))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIF_COMPLETE_ID, notif)
    }

    private fun showErrorNotification(msg: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, DONE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aks)
            .setContentTitle("AKS Export မအောင်မြင်ပါ")
            .setContentText(msg)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_COMPLETE_ID, notif)
    }
}
