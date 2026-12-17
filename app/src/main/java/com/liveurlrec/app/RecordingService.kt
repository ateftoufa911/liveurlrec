package com.liveurlrec.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class RecPhase {
    IDLE, PROBING, RECORDING, FINALIZING, SAVED, ERROR
}

data class RecordingStatus(
    val phase: RecPhase = RecPhase.IDLE,
    val elapsedMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val message: String = "Status: Idle",
    val details: String = "",
    val savedUri: Uri? = null,
    val savedPath: String? = null
)

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.liveurlrec.app.ACTION_START"
        const val ACTION_STOP = "com.liveurlrec.app.ACTION_STOP"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_HEADERS = "extra_headers"
        const val EXTRA_FORCE_REENCODE = "extra_force_reencode"

        private const val CHANNEL_ID = "liveurlrec_recording"
        private const val NOTIFICATION_ID = 4041

        private val _status = MutableStateFlow(RecordingStatus())
        val status: StateFlow<RecordingStatus> = _status
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var timerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var currentSessionId: Long = -1L

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var recordingStartMs: Long = 0L

    private var tempOutputFile: File? = null
    private val recentLogs = ArrayDeque<String>(25)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                @Suppress("UNCHECKED_CAST")
                val headers = (intent.getSerializableExtra(EXTRA_HEADERS) as? HashMap<String, String>)
                    ?: hashMapOf()
                val forceReencode = intent.getBooleanExtra(EXTRA_FORCE_REENCODE, false)

                if (url.isNotBlank()) {
                    startForegroundCompat("Preparing stream recording...")
                    acquireWakeLock()
                    beginRecording(url, headers, forceReencode, isFallbackRetry = false)
                }
            }
            ACTION_STOP -> {
                stopActiveRecording()
            }
        }
        return START_NOT_STICKY
    }

    private fun beginRecording(
        url: String,
        headers: HashMap<String, String>,
        forceReencode: Boolean,
        isFallbackRetry: Boolean
    ) {
        stopRequested = false
        recentLogs.clear()

        serviceScope.launch {
            _status.value = RecordingStatus(
                phase = RecPhase.PROBING,
                message = if (isFallbackRetry) "Retrying with H.264 transcode..." else "Probing stream codecs...",
                details = url
            )
            updateNotification("Probing stream...")

            val canCopyH264 = if (forceReencode || isFallbackRetry) {
                false
            } else {
                probeIsH264(url, headers)
            }

            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "liveurlrec_tmp_$stamp.mp4")
            tempOutputFile = outFile

            val args = buildFfmpegArgs(url, headers, outFile.absolutePath, canCopyH264)
            recordingStartMs = System.currentTimeMillis()

            _status.value = RecordingStatus(
                phase = RecPhase.RECORDING,
                elapsedMs = 0L,
                fileSizeBytes = 0L,
                message = if (canCopyH264) "Recording MP4 (H.264 Stream Copy)" else "Recording MP4 (H.264 libx264 Encode)",
                details = "Output: ${outFile.name}"
            )
            startTimerLoop(outFile)

            val session = FFmpegKit.executeWithArgumentsAsync(
                args,
                { completedSession ->
                    timerJob?.cancel()
                    val rc = completedSession.returnCode
                    val elapsed = System.currentTimeMillis() - recordingStartMs
                    val validFile = outFile.exists() && outFile.length() > 2048L

                    val isCleanFinish = ReturnCode.isSuccess(rc) ||
                        (stopRequested && ReturnCode.isCancel(rc) && validFile)

                    if (isCleanFinish && validFile) {
                        val exported = exportToMovies(outFile)
                        if (exported != null) {
                            _status.value = RecordingStatus(
                                phase = RecPhase.SAVED,
                                elapsedMs = elapsed,
                                fileSizeBytes = exported.third,
                                message = "Saved MP4 (H.264)",
                                details = "Saved to ${exported.second}",
                                savedUri = exported.first,
                                savedPath = exported.second
                            )
                        } else {
                            _status.value = RecordingStatus(
                                phase = RecPhase.ERROR,
                                message = "Failed to export MP4 to Movies",
                                details = outFile.absolutePath
                            )
                        }
                        finishService()
                    } else if (!stopRequested && canCopyH264 && !isFallbackRetry && elapsed < 8000L) {
                        outFile.delete()
                        beginRecording(url, headers, forceReencode = true, isFallbackRetry = true)
                    } else {
                        outFile.delete()
                        val errSummary = recentLogs.takeLast(4).joinToString(" | ")
                        _status.value = RecordingStatus(
                            phase = RecPhase.ERROR,
                            elapsedMs = elapsed,
                            message = if (stopRequested) "Stopped (no video data received)" else "Recording error (code $rc)",
                            details = errSummary.ifBlank { "Unable to read stream. Check URL/DRM/headers." }
                        )
                        finishService()
                    }
                },
                { log ->
                    val text = log.message?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        synchronized(recentLogs) {
                            if (recentLogs.size >= 25) recentLogs.removeFirst()
                            recentLogs.addLast(text)
                        }
                    }
                },
                { stats ->
                    val size = if (outFile.exists()) outFile.length() else stats.size
                    val elapsed = System.currentTimeMillis() - recordingStartMs
                    val bitrateStr = if (stats.bitrate > 0) "${stats.bitrate.toInt()} kbps" else ""
                    val fpsStr = if (stats.videoFps > 0f) String.format(Locale.US, "%.1f fps", stats.videoFps) else ""
                    val infoLine = listOf(fpsStr, bitrateStr).filter { it.isNotEmpty() }.joinToString(" • ")

                    _status.value = _status.value.copy(
                        phase = RecPhase.RECORDING,
                        elapsedMs = elapsed,
                        fileSizeBytes = size,
                        details = infoLine.ifBlank { _status.value.details }
                    )
                }
            )
            currentSessionId = session.sessionId
        }
    }

    private fun stopActiveRecording() {
        stopRequested = true
        timerJob?.cancel()
        _status.value = _status.value.copy(
            phase = RecPhase.FINALIZING,
            message = "Finalizing MP4..."
        )
        updateNotification("Finalizing MP4...")

        if (currentSessionId > 0) {
            FFmpegKit.cancel(currentSessionId)
        } else {
            FFmpegKit.cancel()
            finishService()
        }
    }

    private fun startTimerLoop(outFile: File) {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (true) {
                delay(1000L)
                if (_status.value.phase == RecPhase.RECORDING) {
                    val elapsed = System.currentTimeMillis() - recordingStartMs
                    val size = if (outFile.exists()) outFile.length() else 0L
                    _status.value = _status.value.copy(
                        elapsedMs = elapsed,
                        fileSizeBytes = size
                    )
                    updateNotification("Recording • ${formatDuration(elapsed)} • ${formatSize(size)}")
                }
            }
        }
    }

    private fun probeIsH264(url: String, headers: Map<String, String>): Boolean {
        return try {
            val args = mutableListOf(
                "-v", "quiet",
                "-print_format", "json",
                "-show_streams",
                "-analyzeduration", "4000000",
                "-probesize", "4000000"
            )
            appendNetworkInputArgs(args, url, headers)
            args.add("-i")
            args.add(url)

            val session = FFprobeKit.executeWithArguments(args.toTypedArray())
            if (!ReturnCode.isSuccess(session.returnCode)) return false
            val json = JSONObject(session.output ?: return false)
            val streams = json.optJSONArray("streams") ?: return false
            for (i in 0 until streams.length()) {
                val s = streams.getJSONObject(i)
                if (s.optString("codec_type") == "video") {
                    return s.optString("codec_name").equals("h264", ignoreCase = true)
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildFfmpegArgs(
        url: String,
        headers: Map<String, String>,
        outputPath: String,
        copyH264: Boolean
    ): Array<String> {
        val args = mutableListOf("-y", "-hide_banner", "-loglevel", "warning")
        appendNetworkInputArgs(args, url, headers)

        args.addAll(listOf("-fflags", "+genpts+discardcorrupt"))
        args.addAll(listOf("-i", url))
        args.addAll(listOf("-map", "0:v:0", "-map", "0:a:0?"))

        if (copyH264) {
            args.addAll(listOf("-c:v", "copy"))
        } else {
            args.addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "veryfast",
                    "-tune", "zerolatency",
                    "-crf", "23",
                    "-pix_fmt", "yuv420p"
                )
            )
        }

        args.addAll(listOf("-c:a", "aac", "-b:a", "128k", "-ac", "2"))
        args.addAll(
            listOf(
                "-f", "mp4",
                "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
                outputPath
            )
        )
        return args.toTypedArray()
    }

    private fun appendNetworkInputArgs(
        args: MutableList<String>,
        url: String,
        headers: Map<String, String>
    ) {
        val lower = url.lowercase(Locale.US)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0.0.0 Mobile Safari/537.36"
            args.addAll(listOf("-user_agent", ua))

            val headerLines = StringBuilder()
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", true) && v.isNotBlank()) {
                    headerLines.append(k).append(": ").append(v).append("\r\n")
                }
            }
            if (headerLines.isNotEmpty()) {
                args.addAll(listOf("-headers", headerLines.toString()))
            }

            args.addAll(
                listOf(
                    "-reconnect", "1",
                    "-reconnect_streamed", "1",
                    "-reconnect_delay_max", "5",
                    "-rw_timeout", "15000000"
                )
            )
        } else if (lower.startsWith("rtsp://")) {
            args.addAll(listOf("-rtsp_transport", "tcp"))
        }
    }

    private fun exportToMovies(tempFile: File): Triple<Uri, String, Long>? {
        val fileName = "LiveUrlRec_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val size = tempFile.length()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/LiveUrlRec")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null

                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                tempFile.delete()
                Triple(uri, "Movies/LiveUrlRec/$fileName", size)
            } else {
                @Suppress("DEPRECATION")
                val moviesDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "LiveUrlRec"
                )
                if (!moviesDir.exists()) moviesDir.mkdirs()
                val dest = File(moviesDir, fileName)
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
                Triple(Uri.fromFile(dest), dest.absolutePath, size)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun finishService() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Stream Recording",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LiveUrlRec")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveUrlRec::RecordingLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    override fun onDestroy() {
        timerJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
