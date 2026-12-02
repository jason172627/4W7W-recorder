package com.fourwsevenw.recorder

import android.app.*
import android.app.Service
import android.app.Service.*
import android.content.Context
import android.content.Intent
import android.app.Activity
import android.app.PendingIntent
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import android.os.Environment
import android.content.ContentValues
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.*

class RecorderService : Service() {
    companion object {
        const val ACTION_START = "com.fourwsevenw.recorder.START"
        const val ACTION_STOP = "com.fourwsevenw.recorder.STOP"
        private const val CHANNEL = "recorder"
        private const val NOTIFICATION_ID = 77
        private const val STOP_REQUEST_CODE = 78
    }

    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var isStopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            ACTION_START -> startRecording(intent)
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        createChannel()

        val stopIntent = Intent(this, RecorderService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("4W7W Recorder")
            .setContentText("Recording screen • Tap Stop to finish")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause,
                    "Stop",
                    stopPendingIntent
                ).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val code = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            val data = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra("data", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra("data")
            } ?: throw IllegalStateException("Screen capture permission data is missing")

            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mgr.getMediaProjection(code, data)

            val w = intent.getIntExtra("width", 1920)
            val h = intent.getIntExtra("height", 1080)
            val fps = intent.getIntExtra("fps", 60)
            val br = intent.getIntExtra("bitrate", 12_000_000)

            val name = "4W7W_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/4W7WRecorder"
                )
            }

            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create recording file")
            val fd = contentResolver.openFileDescriptor(uri, "w")?.fileDescriptor
                ?: throw IllegalStateException("Could not open recording file")

            val r = if (Build.VERSION.SDK_INT >= 31) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder = r
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(w, h)
            r.setVideoFrameRate(fps)
            r.setVideoEncodingBitRate(br)
            r.setOutputFile(fd)
            r.prepare()

            val surface = r.surface
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecording()
                }
            }, null)

            projection!!.createVirtualDisplay(
                "4W7WRecorder",
                w,
                h,
                resources.displayMetrics.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
            r.start()
        } catch (e: Exception) {
            stopRecording()
        }
    }

    private fun stopRecording() {
        if (isStopping) return
        isStopping = true

        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.reset()
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null

        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val c = NotificationChannel(
                CHANNEL,
                "Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows the active 4W7W screen recording and its Stop control"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(c)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
