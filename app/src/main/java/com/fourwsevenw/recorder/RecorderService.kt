package com.fourwsevenw.recorder

import android.app.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
    private var windowManager: WindowManager? = null
    private var overlayView: LinearLayout? = null
    private var overlayExpanded = false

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
        val controlMode = getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("controlMode", 0)
        val notificationBuilder = Notification.Builder(this, CHANNEL)
            .setContentTitle("4W7W Recorder")
            .setContentText(if (controlMode == 0) "Recording • use Stop to finish" else "Screen recording is active")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true).setCategory(Notification.CATEGORY_SERVICE)
        if (controlMode == 0) {
            notificationBuilder.addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "STOP", stopAction
            ).build())
        }
        val notification = notificationBuilder.build()

        val audioMode = intent.getIntExtra("audioMode", 0)
        val mic = audioMode == 1 || audioMode == 3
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
            if (getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("controlMode", 0) == 1 && Settings.canDrawOverlays(this)) showFloatingBall()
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
        removeFloatingBall()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }


    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showFloatingBall() {
        if (overlayView != null || !Settings.canDrawOverlays(this)) return
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            val ball = TextView(this).apply {
                text = "4W"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = rounded(Color.rgb(190, 35, 45), dp(24))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                elevation = dp(3).toFloat()
            }
            root.addView(ball)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(8), dp(9), dp(8))
                background = rounded(Color.rgb(28, 30, 35), dp(12))
                visibility = View.GONE
            }
            panel.addView(TextView(this).apply {
                text = "4W7W • RECORDING"
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            panel.addView(TextView(this).apply {
                text = "FPS for next recording"
                textSize = 10f
                setTextColor(Color.LTGRAY)
                setPadding(0, dp(7), 0, dp(3))
            })
            val fpsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
            val fps30 = smallButton("30", prefs.getInt("fps", 1) == 0) {
                prefs.edit().putInt("fps", 0).apply()
                Toast.makeText(this@RecorderService, "30 FPS saved for next recording", Toast.LENGTH_SHORT).show()
            }
            val fps60 = smallButton("60", prefs.getInt("fps", 1) == 1) {
                prefs.edit().putInt("fps", 1).apply()
                Toast.makeText(this@RecorderService, "60 FPS saved for next recording", Toast.LENGTH_SHORT).show()
            }
            fpsRow.addView(fps30, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
            fpsRow.addView(fps60, LinearLayout.LayoutParams(0, dp(34), 1f))
            panel.addView(fpsRow)
            panel.addView(smallButton("STOP RECORDING", true) { stopRecording() },
                LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(7) })
            root.addView(panel, LinearLayout.LayoutParams(dp(158), -2).apply { topMargin = dp(5) })

            val params = WindowManager.LayoutParams(
                dp(50), dp(50),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (resources.displayMetrics.widthPixels - dp(58)).coerceAtLeast(0)
                y = resources.displayMetrics.heightPixels / 3
            }
            ball.setOnTouchListener(object : View.OnTouchListener {
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var moved = false
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX; downY = event.rawY
                            startX = params.x; startY = params.y; moved = false
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                            if (moved) {
                                params.x = (startX + dx).coerceIn(0, resources.displayMetrics.widthPixels - dp(48))
                                params.y = (startY + dy).coerceIn(0, resources.displayMetrics.heightPixels - dp(48))
                                windowManager?.updateViewLayout(root, params)
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!moved) {
                                overlayExpanded = !overlayExpanded
                                panel.visibility = if (overlayExpanded) View.VISIBLE else View.GONE
                                if (overlayExpanded) {
                                    if (params.x > resources.displayMetrics.widthPixels / 2) params.x = (params.x - dp(120)).coerceAtLeast(0)
                                    if (params.y > resources.displayMetrics.heightPixels / 2) params.y = (params.y - dp(120)).coerceAtLeast(0)
                                }
                                params.width = if (overlayExpanded) dp(170) else dp(50)
                                params.height = if (overlayExpanded) -2 else dp(50)
                                windowManager?.updateViewLayout(root, params)
                            }
                            return true
                        }
                    }
                    return false
                }
            })
            windowManager?.addView(root, params)
            overlayView = root
        } catch (error: Exception) {
            android.util.Log.e("4W7WRecorder", "Could not show floating controls", error)
        }
    }

    private fun smallButton(title: String, accent: Boolean, action: () -> Unit): Button =
        Button(this).apply {
            text = title
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(if (accent) Color.rgb(160, 35, 42) else Color.rgb(65, 68, 75), dp(8))
            setPadding(dp(3), 0, dp(3), 0)
            setOnClickListener { action() }
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun removeFloatingBall() {
        try { overlayView?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        overlayView = null
        windowManager = null
        overlayExpanded = false
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "4W7W Recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Notification required while screen recording is active"; setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { stopRecording(); super.onDestroy() }
}