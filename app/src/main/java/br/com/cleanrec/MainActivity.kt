package br.com.cleanrec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.core.app.ActivityCompat

class MainActivity : Activity() {
    private val projectionRequest = 410
    private lateinit var status: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        findViewById<Button>(R.id.start).setOnClickListener { beginCapturePermission() }
        findViewById<Button>(R.id.stop).setOnClickListener {
            startService(Intent(this, ScreenRecordService::class.java).setAction(ScreenRecordService.ACTION_STOP))
            status.text = "Solicitação para parar enviada."
        }
    }

    private fun beginCapturePermission() {
        val audioMode = findViewById<Spinner>(R.id.audio).selectedItemPosition
        if (audioMode == 2 || audioMode == 3) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 411)
                return
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 412)
        }
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
    }

    @Deprecated("Legacy callback required for broad API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != projectionRequest) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "Permissão de captura cancelada."
            return
        }
        val resolution = findViewById<Spinner>(R.id.resolution).selectedItemPosition
        val fps = if (findViewById<Spinner>(R.id.fps).selectedItemPosition == 0) 30 else 60
        val bitrate = intArrayOf(8, 10, 16, 24)[findViewById<Spinner>(R.id.bitrate).selectedItemPosition] * 1_000_000
        val audio = findViewById<Spinner>(R.id.audio).selectedItemPosition
        val service = Intent(this, ScreenRecordService::class.java).apply {
            action = ScreenRecordService.ACTION_START
            putExtra(ScreenRecordService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenRecordService.EXTRA_DATA, data)
            putExtra(ScreenRecordService.EXTRA_RESOLUTION, resolution)
            putExtra(ScreenRecordService.EXTRA_FPS, fps)
            putExtra(ScreenRecordService.EXTRA_BITRATE, bitrate)
            putExtra(ScreenRecordService.EXTRA_AUDIO, audio)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        status.text = "Preparando gravação..."
    }
}
