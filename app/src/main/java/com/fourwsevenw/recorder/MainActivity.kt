package com.fourwsevenw.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.view.View
import android.widget.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface

class MainActivity : Activity() {
    private val requestCapture = 7001
    private val requestMic = 7002
    private val prefs by lazy { getSharedPreferences("recorder_settings", MODE_PRIVATE) }
    private lateinit var resolution: Spinner
    private lateinit var frameRate: Spinner
    private lateinit var bitrate: Spinner
    private lateinit var audioMode: Spinner
    private lateinit var controlMode: Spinner
    private var waitingForOverlayPermission = false
    private lateinit var performanceSwitch: Switch
    private lateinit var idleNotificationSwitch: Switch
    private lateinit var status: TextView
    private val fpsCandidates = listOf(30, 60, 90, 120, 144)
    private val bitrateValues = listOf(8, 12, 16, 20, 25)
    private var activeFpsOptions = listOf(30, 60, 90)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        if (intent?.getBooleanExtra("start_from_overlay", false) == true) {
            window.decorView.post { beginCapture() }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7003)
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 28)
            setBackgroundColor(Color.rgb(12, 13, 16))
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(this).apply {
            text = "4W7W  RECORDER"; textSize = 27f; setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 4); typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        content.addView(label("SCREEN RECORDING • BUILT FOR GAMEPLAY", 12f, Color.LTGRAY))
        status = label("●  Ready to record", 15f, Color.rgb(120, 210, 150))
        status.setPadding(0, 24, 0, 18)
        content.addView(status)
        content.addView(section("VIDEO"))
        resolution = spinner(arrayOf("720p", "1080p", "1440p", "4K (2160p)"), intPref("resolution", 1))
        content.addView(setting("Resolution", resolution))
        activeFpsOptions = supportedFpsForResolution(resolution.selectedItemPosition)
        val savedFps = savedFpsValue()
        frameRate = spinner(activeFpsOptions.map { "$it FPS" }.toTypedArray(),
            activeFpsOptions.indexOf(savedFps).takeIf { it >= 0 } ?: 0)
        resolution.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val previousFps = activeFpsOptions.getOrNull(frameRate.selectedItemPosition) ?: savedFpsValue()
                refreshFrameRateOptions(previousFps)
            }
        }
        content.addView(setting("Frame rate (hardware-supported)", frameRate))
        bitrate = spinner(arrayOf("8 Mbps", "12 Mbps", "16 Mbps", "20 Mbps", "25 Mbps"), savedBitrateIndex())
        content.addView(setting("Video bitrate", bitrate))
        content.addView(section("AUDIO"))
        audioMode = spinner(arrayOf("No audio", "Microphone", "System audio", "Both"), intPref("audioMode", 0))
        content.addView(setting("Audio source", audioMode))
        content.addView(label("System audio capture requires Android 10 or newer and may be restricted by some games.", 12f, Color.LTGRAY))
        content.addView(section("RECORDING CONTROLS"))
        controlMode = spinner(arrayOf("Notification controls", "Small floating ball", "No extra controls"), intPref("controlMode", 0))
        content.addView(setting("Control style", controlMode))
        content.addView(label("The 4W7W ball stays available after stopping. Tap it for Start/Stop, FPS, audio and bitrate. The microphone gets its own small button.", 12f, Color.LTGRAY))
        idleNotificationSwitch = Switch(this).apply {
            text = "Show notification while floating controls are idle"
            setTextColor(Color.WHITE); textSize = 14f
            isChecked = prefs.getBoolean("idleNotification", false)
            setPadding(0, dp(12), 0, dp(8))
        }
        content.addView(idleNotificationSwitch)
        content.addView(label("Optional idle notification. Android's recording notification will still appear during an active recording.", 12f, Color.LTGRAY))
        content.addView(section("OPTIONAL PERFORMANCE"))
        performanceSwitch = Switch(this).apply {
            text = "Game-friendly mode"; setTextColor(Color.WHITE); textSize = 15f
            isChecked = prefs.getBoolean("performance", false); setPadding(0, 12, 0, 12)
        }
        content.addView(performanceSwitch)
        content.addView(label("When enabled, recording uses 30 FPS and 12 Mbps to reduce encoder load. Your selected resolution is kept.", 12f, Color.LTGRAY))
        content.addView(actionButton("START RECORDING", Color.rgb(170, 35, 45)).apply {
            textSize = 16f
            setOnClickListener { saveSettings(); beginCapture() }
        }, LinearLayout.LayoutParams(-1, 58).apply { topMargin = 28; bottomMargin = 10 })
        content.addView(actionButton("STOP RECORDING", Color.rgb(55, 58, 65)).apply {
            setOnClickListener {
                startService(Intent(this@MainActivity, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
                status.text = "Stop requested"
            }
        }, LinearLayout.LayoutParams(-1, 52))
        content.addView(label("Recordings are saved in Movies / 4W7WRecorder.", 12f, Color.LTGRAY).apply { setPadding(0, 22, 0, 0) })
        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)
    }

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
    }
    private fun section(value: String) = TextView(this).apply {
        text = value; textSize = 12f; setTextColor(Color.rgb(220, 70, 70))
        typeface = android.graphics.Typeface.DEFAULT_BOLD; setPadding(0, 24, 0, 8)
    }
    private fun spinner(items: Array<String>, selected: Int) = Spinner(this).apply {
        val darkAdapter = object : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return (convertView as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position)
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedBackground(Color.rgb(35, 37, 43), dp(8), Color.rgb(75, 78, 86))
                }
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return (convertView as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position)
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setBackgroundColor(Color.rgb(30, 32, 38))
                }
            }
        }
        darkAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        adapter = darkAdapter
        setPopupBackgroundDrawable(roundedBackground(Color.rgb(30, 32, 38), dp(8), Color.rgb(75, 78, 86)))
        setSelection(selected.coerceIn(items.indices))
    }
    private fun savedBitrateIndex(): Int {
        val saved = prefs.getInt("bitrate", 16_000_000)
        return if (saved >= 1_000_000) bitrateValues.indexOf(saved / 1_000_000).takeIf { it >= 0 } ?: 2
        else saved.coerceIn(0, bitrateValues.lastIndex)
    }

    private fun savedFpsValue(): Int {
        val saved = prefs.getInt("fps", 60)
        return if (fpsCandidates.contains(saved)) saved else listOf(30, 60, 90)[saved.coerceIn(0, 2)]
    }

    private fun supportedFpsForResolution(resolutionIndex: Int): List<Int> {
        val edge = listOf(1280, 1920, 2560, 3840)[resolutionIndex.coerceIn(0, 3)]
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val ratio = maxOf(sw, sh).toFloat() / minOf(sw, sh).toFloat()
        val width = if (sw >= sh) edge else ((edge / ratio).toInt() / 2) * 2
        val height = if (sw >= sh) ((edge / ratio).toInt() / 2) * 2 else edge
        val capabilities = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            .mapNotNull { info ->
                try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }
                catch (_: Exception) { null }
            }
            .firstOrNull { caps ->
                try { caps.areSizeAndRateSupported(width, height, 30.0) } catch (_: Exception) { false }
            }
        if (capabilities == null) return listOf(30)
        val displayMax = try {
            if (Build.VERSION.SDK_INT >= 23) windowManager.defaultDisplay.mode.refreshRate.toInt() else 60
        } catch (_: Exception) { 60 }
        val maxUsableFps = minOf(displayMax, 144)
        return fpsCandidates.filter { fps ->
            fps <= maxUsableFps && try { capabilities.areSizeAndRateSupported(width, height, fps.toDouble()) }
            catch (_: Exception) { false }
        }.ifEmpty { listOf(30) }
    }

    private fun refreshFrameRateOptions(preferredFps: Int = savedFpsValue()) {
        if (!::frameRate.isInitialized) return
        activeFpsOptions = supportedFpsForResolution(resolution.selectedItemPosition)
        val wanted = preferredFps
        val darkAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item,
            activeFpsOptions.map { "$it FPS" }) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return (convertView as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position); textSize = 15f; setTextColor(Color.WHITE)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedBackground(Color.rgb(35, 37, 43), dp(8), Color.rgb(75, 78, 86))
                }
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return (convertView as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position); textSize = 15f; setTextColor(Color.WHITE)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setBackgroundColor(Color.rgb(30, 32, 38))
                }
            }
        }
        frameRate.adapter = darkAdapter
        frameRate.setPopupBackgroundDrawable(roundedBackground(Color.rgb(30, 32, 38), dp(8), Color.rgb(75, 78, 86)))
        val selectedIndex = activeFpsOptions.indexOf(wanted).takeIf { it >= 0 } ?: 0
        frameRate.setSelection(selectedIndex)
        prefs.edit().putInt("fps", activeFpsOptions[selectedIndex]).apply()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun roundedBackground(fill: Int, radius: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = radius.toFloat(); setStroke(dp(1), stroke)
    }
    private fun actionButton(textValue: String, color: Int) = Button(this).apply {
        text = textValue
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }
        stateListAnimator = null
        setPadding(dp(12), 0, dp(12), 0)
    }
    private fun setting(name: String, control: View): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 8, 0, 4) }
        row.addView(label(name, 14f, Color.WHITE)); row.addView(control)
        return row
    }
    private fun intPref(key: String, fallback: Int) = prefs.getInt(key, fallback)
    private fun saveSettings() {
        prefs.edit().putInt("resolution", resolution.selectedItemPosition)
            .putInt("fps", activeFpsOptions[frameRate.selectedItemPosition.coerceIn(activeFpsOptions.indices)])
            .putInt("bitrate", bitrateValues[bitrate.selectedItemPosition.coerceIn(bitrateValues.indices)] * 1_000_000)
            .putInt("audioMode", audioMode.selectedItemPosition).putInt("controlMode", controlMode.selectedItemPosition)
            .putBoolean("performance", performanceSwitch.isChecked)
            .putBoolean("idleNotification", idleNotificationSwitch.isChecked).apply()
    }
    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermission && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = false
            beginCapture()
        }
    }
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("start_from_overlay", false) == true) {
            window.decorView.post { beginCapture() }
        }
    }

    private fun beginCapture() {
        saveSettings()
        if (controlMode.selectedItemPosition == 1 && !Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            Toast.makeText(this, "Allow display over other apps for the floating ball, then return here.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (controlMode.selectedItemPosition == 1) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_CONTROLS))
        }
        if (audioMode.selectedItemPosition != 0 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), requestMic); return
        }
        requestScreenCapture()
    }
    private fun requestScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), requestCapture)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMic) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) requestScreenCapture()
            else {
                audioMode.setSelection(if (audioMode.selectedItemPosition == 3) 2 else 0); saveSettings()
                Toast.makeText(this, "Microphone permission denied. Recording without audio.", Toast.LENGTH_LONG).show()
                requestScreenCapture()
            }
        }
    }
    @Deprecated("MediaProjection consent is returned through Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestCapture) return
        if (resultCode != RESULT_OK || data == null) { status.text = "Screen capture permission cancelled"; return }
        val longEdge = listOf(1280, 1920, 2560, 3840)[resolution.selectedItemPosition.coerceIn(0, 3)]
        val fps = if (performanceSwitch.isChecked) 30 else activeFpsOptions[frameRate.selectedItemPosition.coerceIn(activeFpsOptions.indices)]
        val rate = if (performanceSwitch.isChecked) 12_000_000 else bitrateValues[bitrate.selectedItemPosition] * 1_000_000
        val service = Intent(this, RecorderService::class.java).apply {
            action = RecorderService.ACTION_START
            putExtra("resultCode", resultCode); putExtra("data", data)
            putExtra("longEdge", longEdge); putExtra("fps", fps)
            putExtra("bitrate", rate); putExtra("audioMode", audioMode.selectedItemPosition)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        status.text = when (controlMode.selectedItemPosition) { 1 -> "●  Recording • tap the floating ball for controls"; 0 -> "●  Recording • use the notification Stop button"; else -> "●  Recording • stop from the app when finished" }
    }
}