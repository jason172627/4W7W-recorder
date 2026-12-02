package com.fourwsevenw.recorder

import android.app.*
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {
    companion object {
        const val ACTION_START = "com.fourwsevenw.recorder.START"
        const val ACTION_STOP = "com.fourwsevenw.recorder.STOP"
        private const val CHANNEL = "4w7w_recording"
        private const val NOTIFICATION_ID = 77
    }

    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var recordingUri: android.net.Uri? = null
    private var stopping = false
    private var recordingStarted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            ACTION_START -> {
                if (recorder != null) stopRecording()
                stopping = false
                recordingStarted = false
                startRecording(intent)
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        createChannel()
        val stopIntent = Intent(this, RecorderService::class.java).setAction(ACTION_STOP)
        val stopAction = PendingIntent.getService(this, 78, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("4W7W Recorder is recording")
            .setContentText("Recording screen • tap Stop to finish")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "STOP", stopAction).build())
            .build()

        val mic = intent.getBooleanExtra("mic", false)
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (mic && Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, types)
        } else startForeground(NOTIFICATION_ID, notification)

        try {
            val resultCode = intent.getIntExtra("resultCode", 0)
            val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
            val permissionData = data ?: error("Screen capture permission data is missing")
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, permissionData)

            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels
            val longEdge = intent.getIntExtra("longEdge", 1920)
            val aspect = maxOf(screenW, screenH).toFloat() / minOf(screenW, screenH).toFloat()
            val width: Int
            val height: Int
            if (screenW >= screenH) {
                width = longEdge
                height = ((longEdge / aspect).toInt() / 2) * 2
            } else {
                height = longEdge
                width = ((longEdge / aspect).toInt() / 2) * 2
            }
            val fps = intent.getIntExtra("fps", 60).coerceIn(24, 60)
            val videoBitrate = intent.getIntExtra("bitrate", 16_000_000).coerceIn(4_000_000, 40_000_000)
            val fileName = "4W7W_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/4W7WRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            recordingUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create recording file")
            outputDescriptor = contentResolver.openFileDescriptor(recordingUri!!, "w")
                ?: error("Could not open recording file")

            val mediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            recorder = mediaRecorder
            if (mic) mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (mic) {
                mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mediaRecorder.setAudioChannels(1)
                mediaRecorder.setAudioSamplingRate(44100)
                mediaRecorder.setAudioEncodingBitRate(128_000)
            }
            mediaRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mediaRecorder.setVideoSize(width, height)
            mediaRecorder.setVideoFrameRate(fps)
            mediaRecorder.setVideoEncodingBitRate(videoBitrate)
            mediaRecorder.setOutputFile(outputDescriptor!!.fileDescriptor)
            mediaRecorder.prepare()
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopRecording() }
            }, null)
            virtualDisplay = projection!!.createVirtualDisplay("4W7WRecorder", width, height,
                metrics.densityDpi, android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                mediaRecorder.surface, null, null)
            mediaRecorder.start()
            recordingStarted = true
        } catch (error: Exception) {
            android.util.Log.e("4W7WRecorder", "Recording failed", error)
            stopRecording()
        }
    }

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        try { recorder?.stop() } catch (_: Exception) { recordingStarted = false }
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { recorder?.reset(); recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        try { outputDescriptor?.close() } catch (_: Exception) { }
        outputDescriptor = null
        recordingUri?.let { uri ->
            if (recordingStarted) {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
            } else contentResolver.delete(uri, null, null)
        }
        recordingUri = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "4W7W Recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Persistent notification with a Stop recording action"; setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { stopRecording(); super.onDestroy() }
}