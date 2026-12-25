package com.pro.recorder

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.runtime.*

enum class Mode { SCREEN_AUDIO, VIDEO, AUDIO, SHOT }
enum class State { IDLE, COUNTDOWN, RECORDING, PAUSED }

object Rec {
    var state by mutableStateOf(State.IDLE)
    var banked = 0L
    var since = 0L
    fun elapsed() = banked + if (state == State.RECORDING) SystemClock.elapsedRealtime() - since else 0L
}

class RecorderService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var ended = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "start" -> begin(intent)
            "pause" -> if (Rec.state == State.RECORDING) runCatching {
                recorder?.pause()
                Rec.banked = Rec.elapsed()
                Rec.state = State.PAUSED
                notifyState("Paused")
            }
            "resume" -> if (Rec.state == State.PAUSED) runCatching {
                recorder?.resume()
                Rec.since = SystemClock.elapsedRealtime()
                Rec.state = State.RECORDING
                notifyState("Recording")
            }
            "stop" -> finish(Rec.state != State.COUNTDOWN)
        }
        return START_NOT_STICKY
    }

    private fun action(name: String) = Notification.Action.Builder(
        null, name.replaceFirstChar { it.uppercase() },
        PendingIntent.getService(this, name.hashCode(),
            Intent(this, RecorderService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
    ).build()

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_LOW))
        val b = Notification.Builder(this, "rec").setSmallIcon(R.drawable.logo)
            .setContentTitle("PRO SCREEN RECORDER").setContentText(text).setOngoing(true)
        if (Rec.state == State.RECORDING) b.addAction(action("pause"))
        if (Rec.state == State.PAUSED) b.addAction(action("resume"))
        b.addAction(action("stop"))
        return b.build()
    }

    private fun notifyState(text: String) =
        getSystemService(NotificationManager::class.java).notify(1, notification(text))

    private fun begin(i: Intent) {
        ended = false
        val mode = Mode.valueOf(i.getStringExtra("mode")!!)
        val mic = i.getBooleanExtra("mic", false)
        Rec.banked = 0
        Rec.state = State.COUNTDOWN
        var type = 0
        if (mode != Mode.AUDIO) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (mic && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            val n = notification("Starting…")
            if (type == 0) startForeground(1, n) else startForeground(1, n, type)
            if (mode != Mode.AUDIO) {
                val data = i.getParcelableExtra<Intent>("data")!!
                projection = getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(i.getIntExtra("code", 0), data)
                projection!!.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() = finish(Rec.state != State.COUNTDOWN)
                }, handler)
            }
        } catch (e: Exception) { fail(e); return }
        val seconds = if (mode == Mode.SHOT) 1 else i.getIntExtra("delay", 3)
        handler.postDelayed({
            try { if (mode == Mode.SHOT) screenshot() else record(mode, mic, i) }
            catch (e: Exception) { fail(e) }
        }, seconds * 1000L)
    }

    private fun create(collection: Uri, folder: String, name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/ProScreenRecorder")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return contentResolver.insert(collection, values)!!.also { uri = it }
    }

    private fun screenSize(short: Int): Pair<Int, Int> {
        val b = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val scale = short.toFloat() / minOf(b.width(), b.height())
        fun fit(v: Int) = (v * scale).toInt() / 16 * 16
        return fit(b.width()) to fit(b.height())
    }

    private fun mirror(w: Int, h: Int, surface: android.view.Surface) {
        display = projection!!.createVirtualDisplay("pro", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
    }

    private fun record(mode: Mode, mic: Boolean, i: Intent) {
        val video = mode != Mode.AUDIO
        val stamp = System.currentTimeMillis()
        val target = if (video)
            create(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies", "PRO_$stamp.mp4", "video/mp4")
        else create(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music", "PRO_$stamp.m4a", "audio/mp4")
        pfd = contentResolver.openFileDescriptor(target, "rw")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = r
        val (w, h) = screenSize(i.getIntExtra("res", 1080))
        val fps = i.getIntExtra("fps", 30)
        if (mic) r.setAudioSource(MediaRecorder.AudioSource.MIC)
        if (video) r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(pfd!!.fileDescriptor)
        if (mic) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(128000)
        }
        if (video) {
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(w, h)
            r.setVideoFrameRate(fps)
            r.setVideoEncodingBitRate((w * h * fps * 0.12).toInt())
        }
        r.prepare()
        if (video) mirror(w, h, r.surface)
        r.start()
        Rec.since = SystemClock.elapsedRealtime()
        Rec.state = State.RECORDING
        notifyState("Recording")
    }

    private fun screenshot() {
        val (w, h) = screenSize(1080)
        val source = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = source
        var done = false
        source.setOnImageAvailableListener({
            val image = if (done) null else source.acquireLatestImage()
            if (image != null) {
                done = true
                try {
                    val plane = image.planes[0]
                    val full = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    image.close()
                    val target = create(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures",
                        "PRO_${System.currentTimeMillis()}.png", "image/png")
                    contentResolver.openOutputStream(target)!!.use {
                        Bitmap.createBitmap(full, 0, 0, w, h).compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    finish(true)
                } catch (e: Exception) { fail(e) }
            }
        }, handler)
        mirror(w, h, source.surface)
    }

    private fun fail(e: Exception) {
        Toast.makeText(this, "Capture failed: ${e.message}", Toast.LENGTH_LONG).show()
        finish(false)
    }

    private fun finish(keep: Boolean) {
        if (ended) return
        ended = true
        handler.removeCallbacksAndMessages(null)
        var ok = keep
        recorder?.let { r -> if (runCatching { r.stop() }.isFailure) ok = false; r.release() }
        display?.release()
        reader?.close()
        projection?.stop()
        pfd?.close()
        uri?.let {
            if (ok) contentResolver.update(it, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else contentResolver.delete(it, null, null)
        }
        recorder = null; display = null; reader = null; projection = null; pfd = null; uri = null
        Rec.state = State.IDLE
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { finish(true); super.onDestroy() }
}
