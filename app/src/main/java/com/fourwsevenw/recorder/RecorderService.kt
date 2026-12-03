package com.fourwsevenw.recorder

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class RecorderService : Service() {
    companion object {
        const val ACTION_START = "com.fourwsevenw.recorder.START"
        const val ACTION_STOP = "com.fourwsevenw.recorder.STOP"
        const val ACTION_MIC_TOGGLE = "com.fourwsevenw.recorder.MIC_TOGGLE"
        const val ACTION_CONTROLS = "com.fourwsevenw.recorder.CONTROLS"
        const val ACTION_END = "com.fourwsevenw.recorder.END"
        private const val CHANNEL = "4w7w_recording"
        private const val NOTIFICATION_ID = 77
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var descriptor: android.os.ParcelFileDescriptor? = null
    private var uri: android.net.Uri? = null
    private var mic: AudioRecord? = null
    private var playback: AudioRecord? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val micMuted = AtomicBoolean(false)
    private var stopping = false
    private var started = false
    private var audioMode = 0
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    // Surface-input video timestamps can be based on time since boot; normalize each track to zero.
    private var firstVideoPtsUs: Long? = null
    private var firstAudioPtsUs: Long? = null
    private val muxLock = Any()
    private data class Sample(val data: ByteArray, val pts: Long, val flags: Int, val video: Boolean)
    private val queued = ArrayList<Sample>()
    private var wm: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var expanded = false
    private var micButton: TextView? = null
    private var statusLabel: TextView? = null
    private var recordButton: Button? = null
    private var fpsButton: Button? = null
    private var bitrateButton: Button? = null
    private var audioModeButton: Button? = null
    private var micParams: WindowManager.LayoutParams? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONTROLS -> {
                stopping = false
                audioMode = getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("audioMode", 0)
                createChannel()
                showBall()
                showIdleNotification()
            }
            ACTION_STOP -> stopRecording()
            ACTION_END -> {
                if (running.get()) stopRecording(true) else {
                    removeBall()
                    getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopping = true
                    stopSelf()
                }
            }
            ACTION_MIC_TOGGLE -> toggleMic()
            ACTION_START -> {
                if (running.get()) stopRecording()
                stopping = false
                started = false
                firstVideoPtsUs = null
                firstAudioPtsUs = null
                startRecording(intent)
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        createChannel()
        audioMode = intent.getIntExtra("audioMode", 0)
        micMuted.set(false)
        val hasMic = audioMode == 1 || audioMode == 3
        val hasSystem = audioMode == 2 || audioMode == 3
        val control = getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("controlMode", 0)
        val stopPi = PendingIntent.getService(this, 78, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val nb = Notification.Builder(this, CHANNEL).setContentTitle("4W7W Recorder")
            .setContentText("Screen recording is active").setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true).setCategory(Notification.CATEGORY_SERVICE)
        if (control == 0) nb.addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "STOP", stopPi).build())
        if (hasMic) {
            val micPi = PendingIntent.getService(this, 79, Intent(this, RecorderService::class.java).setAction(ACTION_MIC_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nb.addAction(Notification.Action.Builder(android.R.drawable.ic_lock_silent_mode, "TOGGLE MIC", micPi).build())
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (hasMic && Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, nb.build(), types) else startForeground(NOTIFICATION_ID, nb.build())

        try {
            val result = intent.getIntExtra("resultCode", 0)
            val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
            projection = (getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
                .getMediaProjection(result, data ?: error("Screen-capture permission is missing"))

            val dm = resources.displayMetrics
            val sw = dm.widthPixels
            val sh = dm.heightPixels
            val edge = intent.getIntExtra("longEdge", 1920)
            val ratio = maxOf(sw, sh).toFloat() / minOf(sw, sh).toFloat()
            val width = if (sw >= sh) edge else ((edge / ratio).toInt() / 2) * 2
            val height = if (sw >= sh) ((edge / ratio).toInt() / 2) * 2 else edge
            val fps = intent.getIntExtra("fps", 60).coerceIn(30, 240)
            val bitRate = intent.getIntExtra("bitrate", 16_000_000).coerceIn(4_000_000, 40_000_000)

            val fileName = "4W7W_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/4W7WRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("Cannot create output file")
            descriptor = contentResolver.openFileDescriptor(uri!!, "w") ?: error("Cannot open output file")
            muxer = MediaMuxer(descriptor!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surface = videoCodec!!.createInputSurface()
            videoCodec!!.start()

            if (audioMode != 0) prepareAudio(hasMic, hasSystem)

            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopRecording() }
            }, null)
            display = projection!!.createVirtualDisplay("4W7WRecorder", width, height, dm.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

            running.set(true)
            videoThread = Thread { videoDrainLoop() }.also { it.start() }
            if (audioMode != 0) audioThread = Thread { audioLoop() }.also { it.start() }
            started = true
            if (control == 1 && Settings.canDrawOverlays(this)) {
                showBall()
                updateOverlayState()
            }
        } catch (e: Exception) {
            android.util.Log.e("4W7WRecorder", "Start failed", e)
            Toast.makeText(this, "Could not start: ${e.message}", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    private fun prepareAudio(useMic: Boolean, usePlayback: Boolean) {
        check(Build.VERSION.SDK_INT >= 29 || !usePlayback) { "System audio requires Android 10+" }
        val rate = 44100
        val mask = AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { "Audio input is unsupported" }
        val size = maxOf(min * 2, 8192)
        fun makeRecord(source: Int): AudioRecord = AudioRecord.Builder().setAudioSource(source)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(size).build()
        if (useMic) {
            mic = makeRecord(MediaRecorder.AudioSource.MIC)
            check(mic!!.state == AudioRecord.STATE_INITIALIZED) { "Microphone initialization failed" }
            mic!!.startRecording()
        }
        if (usePlayback) {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            playback = AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(size).build()
            check(playback!!.state == AudioRecord.STATE_INITIALIZED) { "System audio capture could not initialize" }
            playback!!.startRecording()
        }
        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun audioLoop() {
        val count = 2048
        val m = ShortArray(count)
        val s = ShortArray(count)
        val mixed = ShortArray(count)
        var frames = 0L
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            java.util.Arrays.fill(m, 0)
            java.util.Arrays.fill(s, 0)
            // Blocking reads prevent the AAC encoder from being fed mostly zero-filled
            // buffers when AudioRecord has not produced a complete non-blocking read.
            val micRead = mic?.read(m, 0, count, AudioRecord.READ_BLOCKING) ?: 0
            if (micRead < count) java.util.Arrays.fill(m, micRead.coerceAtLeast(0), count, 0)
            if (micMuted.get()) java.util.Arrays.fill(m, 0)
            val playbackRead = playback?.read(s, 0, count, AudioRecord.READ_BLOCKING) ?: 0
            if (playbackRead < count) java.util.Arrays.fill(s, playbackRead.coerceAtLeast(0), count, 0)
            if (micRead < 0 || playbackRead < 0) {
                android.util.Log.w("4W7WRecorder", "AudioRecord read result: mic=$micRead playback=$playbackRead")
            }
            for (i in 0 until count) mixed[i] = (m[i].toInt() + s[i].toInt()).coerceIn(-32768, 32767).toShort()
            val codec = audioCodec ?: break
            val index = codec.dequeueInputBuffer(10000)
            if (index >= 0) {
                val input = codec.getInputBuffer(index)!!
                input.clear()
                mixed.forEach { input.putShort(it) }
                codec.queueInputBuffer(index, 0, count * 2, frames * 1_000_000L / 44100L, 0)
                frames += count / 2
            }
            drain(codec, false, info)
        }
        val codec = audioCodec ?: return
        try {
            var idx = codec.dequeueInputBuffer(10000)
            if (idx < 0) idx = codec.dequeueInputBuffer(10000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, frames * 1_000_000L / 44100L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        } catch (_: Exception) { }
        var eos = false
        while (!eos) { eos = drain(codec, true, info); if (!eos) Thread.sleep(5) }
    }

    private fun videoDrainLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        while (running.get()) { drain(codec, false, info); try { Thread.sleep(5) } catch (_: Exception) { } }
        try { codec.signalEndOfInputStream() } catch (_: Exception) { }
        var eos = false
        while (!eos) { eos = drain(codec, true, info); if (!eos) Thread.sleep(5) }
    }

    private fun drain(codec: MediaCodec, wait: Boolean, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val index = try { codec.dequeueOutputBuffer(info, if (wait) 10000 else 0) } catch (_: Exception) { return true }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(muxLock) {
                    val m = muxer ?: return true
                    if (codec === videoCodec) videoTrack = m.addTrack(codec.outputFormat) else audioTrack = m.addTrack(codec.outputFormat)
                    startMuxerIfReady()
                }
                index >= 0 -> {
                    val b = codec.getOutputBuffer(index)
                    if (b != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val data = ByteArray(info.size)
                        b.position(info.offset); b.limit(info.offset + info.size); b.get(data)
                        synchronized(muxLock) {
                            val isVideo = codec === videoCodec
                            val rawPts = info.presentationTimeUs
                            val basePts = if (isVideo) {
                                if (firstVideoPtsUs == null) firstVideoPtsUs = rawPts
                                firstVideoPtsUs!!
                            } else {
                                if (firstAudioPtsUs == null) firstAudioPtsUs = rawPts
                                firstAudioPtsUs!!
                            }
                            val normalizedPts = (rawPts - basePts).coerceAtLeast(0L)
                            if (muxerStarted) writeSample(data, normalizedPts, info.flags, isVideo)
                            else if (queued.size < 300) queued.add(Sample(data, normalizedPts, info.flags, isVideo))
                        }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    if (eos) return true
                }
            }
        }
    }

    private fun startMuxerIfReady() {
        if (!muxerStarted && videoTrack >= 0 && (audioMode == 0 || audioTrack >= 0)) {
            muxer?.start()
            muxerStarted = true
            queued.sortedBy { it.pts }.forEach { writeSample(it.data, it.pts, it.flags, it.video) }
            queued.clear()
        }
    }

    private fun writeSample(data: ByteArray, pts: Long, flags: Int, isVideo: Boolean) {
        val track = if (isVideo) videoTrack else audioTrack
        if (track < 0) return
        try {
            val info = MediaCodec.BufferInfo().apply { set(0, data.size, pts, flags) }
            muxer?.writeSampleData(track, ByteBuffer.wrap(data), info)
        } catch (e: Exception) { android.util.Log.e("4W7WRecorder", "Muxer error", e) }
    }

    private fun toggleMic() {
        if (audioMode != 1 && audioMode != 3) return
        val muted = !micMuted.get()
        micMuted.set(muted)
        micButton?.text = if (muted) "M" else "MIC"
        Toast.makeText(this, if (muted) "Microphone muted" else "Microphone unmuted", Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording(endApp: Boolean = false) {
        if (stopping) return
        stopping = true
        running.set(false)
        try { mic?.stop() } catch (_: Exception) { }
        try { playback?.stop() } catch (_: Exception) { }
        try { audioThread?.join(3000) } catch (_: Exception) { }
        try { videoThread?.join(3000) } catch (_: Exception) { }
        try { display?.release() } catch (_: Exception) { }
        display = null
        try { mic?.release(); playback?.release() } catch (_: Exception) { }
        mic = null; playback = null
        try { audioCodec?.stop(); audioCodec?.release() } catch (_: Exception) { }
        audioCodec = null
        try { videoCodec?.stop(); videoCodec?.release() } catch (_: Exception) { }
        videoCodec = null
        val validFile = synchronized(muxLock) {
            val valid = muxerStarted
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
            muxer = null; muxerStarted = false; videoTrack = -1; audioTrack = -1; queued.clear(); firstVideoPtsUs = null; firstAudioPtsUs = null
            valid
        }
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        try { descriptor?.close() } catch (_: Exception) { }
        descriptor = null
        uri?.let { u ->
            if (started && validFile) contentResolver.update(u, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null) else contentResolver.delete(u, null, null)
        }
        uri = null
        started = false
        val keepControls = !endApp &&
            getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("controlMode", 0) == 1
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (keepControls) {
            stopping = false
            audioMode = getSharedPreferences("recorder_settings", MODE_PRIVATE).getInt("audioMode", 0)
            showBall()
            updateOverlayState()
            showIdleNotification()
        } else {
            removeBall()
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            stopSelf()
        }
    }

    private fun showIdleNotification() {
        val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
        if (running.get() || !prefs.getBoolean("idleNotification", false)) {
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            return
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("4W7W Recorder")
            .setContentText("Floating controls are ready")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun openRecorder() {
        try {
            val launch = Intent(this, MainActivity::class.java)
                .putExtra("start_from_overlay", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(
                this, 81, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            pending.send()
        } catch (e: Exception) {
            Toast.makeText(this, "Open 4W7W Recorder to start", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun showBall() {
        if (!Settings.canDrawOverlays(this)) return
        if (overlay != null) { updateOverlayState(); return }
        try {
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(3), dp(3), dp(3), dp(3)) }
            val ball = TextView(this).apply {
                text = "4W7W"; textSize = 10f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                gravity = Gravity.CENTER; background = rounded(Color.rgb(190, 35, 45), dp(24))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            root.addView(ball)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(9), dp(8), dp(9), dp(8))
                background = rounded(Color.rgb(28, 30, 35), dp(12)); visibility = View.GONE
            }
            statusLabel = TextView(this).apply {
                text = if (running.get()) "4W7W • RECORDING" else "4W7W • READY"
                textSize = 10f; setTextColor(Color.WHITE)
            }
            panel.addView(statusLabel)
            panel.addView(TextView(this).apply { text = "FPS for next recording"; textSize = 10f; setTextColor(Color.LTGRAY); setPadding(0, dp(7), 0, dp(3)) })
            val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
            val fpsChoices = supportedFpsChoices()
            val currentFps = prefs.getInt("fps", 60)
            fpsButton = button("FPS: ${if (fpsChoices.contains(currentFps)) currentFps else fpsChoices.first()}") {
                val current = prefs.getInt("fps", 60)
                val index = fpsChoices.indexOf(current).takeIf { it >= 0 } ?: 0
                val next = fpsChoices[(index + 1) % fpsChoices.size]
                prefs.edit().putInt("fps", next).apply()
                fpsButton?.text = "FPS: $next"
                Toast.makeText(this@RecorderService, "FPS saved for next recording", Toast.LENGTH_SHORT).show()
            }
            panel.addView(fpsButton, LinearLayout.LayoutParams(-1, dp(34)))
            bitrateButton = button("BITRATE: ${prefs.getInt("bitrate", 16_000_000) / 1_000_000} Mbps") {
                val rates = listOf(8, 12, 16, 20, 25).map { it * 1_000_000 }
                val current = prefs.getInt("bitrate", 16_000_000)
                val index = rates.indexOf(current).takeIf { it >= 0 } ?: 2
                val next = rates[(index + 1) % rates.size]
                prefs.edit().putInt("bitrate", next).apply()
                bitrateButton?.text = "BITRATE: ${next / 1_000_000} Mbps"
                Toast.makeText(this@RecorderService, "Bitrate saved for next recording", Toast.LENGTH_SHORT).show()
            }
            panel.addView(bitrateButton, LinearLayout.LayoutParams(-1, dp(34)).apply { topMargin = dp(5) })
            audioModeButton = button("AUDIO: " + listOf("OFF", "MIC", "SYSTEM", "BOTH")[prefs.getInt("audioMode", 0).coerceIn(0, 3)]) {
                val next = (prefs.getInt("audioMode", 0) + 1) % 4
                prefs.edit().putInt("audioMode", next).apply()
                audioModeButton?.text = "AUDIO: " + listOf("OFF", "MIC", "SYSTEM", "BOTH")[next]
                if (!running.get()) audioMode = next
                updateMicBubble()
                Toast.makeText(this@RecorderService, "Audio mode saved for next recording", Toast.LENGTH_SHORT).show()
            }
            panel.addView(audioModeButton, LinearLayout.LayoutParams(-1, dp(34)).apply { topMargin = dp(5) })
            recordButton = button(if (running.get()) "STOP RECORDING" else "START RECORDING", true) {
                if (running.get()) stopRecording() else openRecorder()
            }
            panel.addView(recordButton, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(7) })
            panel.addView(button("END APP") {
                if (running.get()) stopRecording(true) else {
                    removeBall()
                    getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                    stopping = true
                    stopSelf()
                }
            }, LinearLayout.LayoutParams(-1, dp(32)).apply { topMargin = dp(5) })
            root.addView(panel, LinearLayout.LayoutParams(dp(190), -2).apply { topMargin = dp(5) })
            val p = WindowManager.LayoutParams(dp(50), dp(50), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (resources.displayMetrics.widthPixels - dp(58)).coerceAtLeast(0)
                y = resources.displayMetrics.heightPixels / 3
            }
            ball.setOnTouchListener(object : View.OnTouchListener {
                var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
                override fun onTouch(v: View, e: MotionEvent): Boolean {
                    when (e.action) {
                        MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false; return true }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                            if (moved) {
                                p.x = (startX + dx).coerceIn(0, resources.displayMetrics.widthPixels - dp(48))
                                p.y = (startY + dy).coerceIn(0, resources.displayMetrics.heightPixels - dp(48))
                                wm?.updateViewLayout(root, p)
                            }; return true
                        }
                        MotionEvent.ACTION_UP -> if (!moved) {
                            expanded = !expanded; panel.visibility = if (expanded) View.VISIBLE else View.GONE
                            if (expanded) {
                                if (p.x > resources.displayMetrics.widthPixels / 2) p.x = (p.x - dp(150)).coerceAtLeast(0)
                                if (p.y > resources.displayMetrics.heightPixels / 2) p.y = (p.y - dp(120)).coerceAtLeast(0)
                            }
                            p.width = if (expanded) dp(195) else dp(50)
                            p.height = if (expanded) -2 else dp(50)
                            wm?.updateViewLayout(root, p); return true
                        }
                    }
                    return false
                }
            })
            wm?.addView(root, p); overlay = root
            updateMicBubble()
        } catch (e: Exception) { android.util.Log.e("4W7WRecorder", "Overlay error", e) }
    }

    private fun supportedFpsChoices(): List<Int> {
        val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
        val edge = listOf(1280, 1920, 2560, 3840)[prefs.getInt("resolution", 1).coerceIn(0, 3)]
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val ratio = maxOf(sw, sh).toFloat() / minOf(sw, sh).toFloat()
        val width = if (sw >= sh) edge else ((edge / ratio).toInt() / 2) * 2
        val height = if (sw >= sh) ((edge / ratio).toInt() / 2) * 2 else edge
        val caps = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            .mapNotNull { info ->
                try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }
                catch (_: Exception) { null }
            }
            .firstOrNull { video ->
                try { video.areSizeAndRateSupported(width, height, 30.0) } catch (_: Exception) { false }
            } ?: return listOf(30)
        return listOf(30, 60, 90, 120, 144, 165, 180, 200, 240).filter { fps ->
            try { caps.areSizeAndRateSupported(width, height, fps.toDouble()) }
            catch (_: Exception) { false }
        }.ifEmpty { listOf(30) }
    }

    private fun updateOverlayState() {
        statusLabel?.text = if (running.get()) "4W7W • RECORDING" else "4W7W • READY"
        recordButton?.text = if (running.get()) "STOP RECORDING" else "START RECORDING"
        val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
        val fpsChoices = supportedFpsChoices()
        val selectedFps = prefs.getInt("fps", 60)
        fpsButton?.text = "FPS: ${if (fpsChoices.contains(selectedFps)) selectedFps else fpsChoices.first()}"
        bitrateButton?.text = "BITRATE: ${prefs.getInt("bitrate", 16_000_000) / 1_000_000} Mbps"
        audioModeButton?.text = "AUDIO: " + listOf("OFF", "MIC", "SYSTEM", "BOTH")[prefs.getInt("audioMode", 0).coerceIn(0, 3)]
        updateMicBubble()
    }

    private fun updateMicBubble() {
        val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
        val mode = if (running.get()) audioMode else prefs.getInt("audioMode", audioMode)
        val shouldShow = mode == 1 || mode == 3
        if (!shouldShow || !Settings.canDrawOverlays(this)) {
            try { micButton?.let { wm?.removeView(it) } } catch (_: Exception) { }
            micButton = null
            micParams = null
            return
        }
        if (micButton != null) {
            micButton?.text = if (micMuted.get()) "M" else "MIC"
            return
        }
        try {
            if (wm == null) wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val bubble = TextView(this).apply {
                text = if (micMuted.get()) "M" else "MIC"
                textSize = 9f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = rounded(Color.rgb(55, 58, 65), dp(24))
            }
            val prefs = getSharedPreferences("recorder_settings", MODE_PRIVATE)
            val screenWidth = resources.displayMetrics.widthPixels
            val screenHeight = resources.displayMetrics.heightPixels
            val params = WindowManager.LayoutParams(
                dp(48), dp(42), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = prefs.getInt("mic_x", (screenWidth - dp(58)).coerceAtLeast(0))
                    .coerceIn(0, (screenWidth - dp(48)).coerceAtLeast(0))
                y = prefs.getInt("mic_y", screenHeight / 3 + dp(54))
                    .coerceIn(0, (screenHeight - dp(42)).coerceAtLeast(0))
            }
            bubble.setOnTouchListener(object : View.OnTouchListener {
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var moved = false
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            startX = params.x
                            startY = params.y
                            moved = false
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                            if (moved) {
                                params.x = (startX + dx).coerceIn(0, (screenWidth - dp(48)).coerceAtLeast(0))
                                params.y = (startY + dy).coerceIn(0, (screenHeight - dp(42)).coerceAtLeast(0))
                                try { wm?.updateViewLayout(bubble, params) } catch (_: Exception) { }
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (moved) {
                                prefs.edit().putInt("mic_x", params.x).putInt("mic_y", params.y).apply()
                            } else {
                                toggleMic()
                            }
                            return true
                        }
                        MotionEvent.ACTION_CANCEL -> return true
                    }
                    return true
                }
            })
            wm?.addView(bubble, params)
            micButton = bubble
            micParams = params
        } catch (e: Exception) { android.util.Log.e("4W7WRecorder", "Mic overlay error", e) }
    }

    private fun button(label: String, accent: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = label; textSize = 10f; isAllCaps = false; setTextColor(Color.WHITE)
        background = rounded(if (accent) Color.rgb(160, 35, 42) else Color.rgb(65, 68, 75), dp(8))
        setPadding(dp(3), 0, dp(3), 0); setOnClickListener { action() }
    }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }
    private fun removeBall() {
        try { overlay?.let { wm?.removeView(it) } } catch (_: Exception) { }
        try { micButton?.let { wm?.removeView(it) } } catch (_: Exception) { }
        overlay = null; micButton = null; micParams = null; statusLabel = null; recordButton = null; fpsButton = null; bitrateButton = null; audioModeButton = null; wm = null; expanded = false
    }
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val c = NotificationChannel(CHANNEL, "4W7W Recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Required while screen recording is active"; setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(c)
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        if (!stopping) {
            if (running.get()) stopRecording(true) else removeBall()
        }
        super.onDestroy()
    }
}