package com.fourwsevenw.recorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val REQUEST_CAPTURE = 7001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        layout.addView(TextView(this).apply { text = "4W7W Recorder"; textSize = 26f })
        layout.addView(TextView(this).apply { text = "Experimental hardware-encoded screen recorder"; textSize = 14f })
        status = TextView(this).apply { text = "Ready"; textSize = 16f }
        layout.addView(status)
        layout.addView(Button(this).apply {
            text = "Start 1080p / 60 FPS recording"
            setOnClickListener {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_CAPTURE)
            }
        })
        layout.addView(Button(this).apply {
            text = "Stop recording"
            setOnClickListener {
                startService(Intent(this@MainActivity, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
                status.text = "Stop requested."
            }
        })
        setContentView(layout)
    }

    @Deprecated("Use Activity Result API in a later revision")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START
                putExtra("resultCode", resultCode)
                putExtra("data", data)
                putExtra("width", 1920)
                putExtra("height", 1080)
                putExtra("fps", 60)
                putExtra("bitrate", 12_000_000)
            }
            startForegroundService(i)
            status.text = "Recording started. Use Stop recording to finish."
        } else if (requestCode == REQUEST_CAPTURE) status.text = "Screen capture permission cancelled."
    }
}
