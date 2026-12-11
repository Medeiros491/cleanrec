package br.com.cleanrec

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * First implementation milestone: hardware H.264 video capture.
 * Audio modes are represented in the UI; audio capture/mixing is intentionally
 * not started until the video pipeline is validated on the target device.
 */
class ScreenRecordService : Service() {
    companion object {
        const val ACTION_START = "br.com.cleanrec.START"
        const val ACTION_STOP = "br.com.cleanrec.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"
        const val EXTRA_RESOLUTION = "resolution"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_AUDIO = "audio"
        private const val CHANNEL = "cleanrec_recording"
        private const val NOTIFICATION_ID = 7
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrack = -1
    private var outputFd: FileDescriptor? = null
    private var outputUri: android.net.Uri? = null
    private var recording = false
    private var drainThread: Thread? = null
    private var width = 1280
    private var height = 720

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecording()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START) {
            try { startRecording(intent) } catch (t: Throwable) {
                android.util.Log.e("CleanRec", "Falha ao iniciar", t)
                stopRecording()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        createNotificationChannel()
        val audioMode = intent.getIntExtra(EXTRA_AUDIO, 0)
        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (audioMode == 2 || audioMode == 3)
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification(), type)
            else startForeground(NOTIFICATION_ID, notification())
        } else startForeground(NOTIFICATION_ID, notification())

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java) else intent.getParcelableExtra(EXTRA_DATA)
        require(data != null && resultCode == Activity.RESULT_OK) { "Permissão de captura ausente" }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val landscape = metrics.widthPixels >= metrics.heightPixels
        val longSide = if (intent.getIntExtra(EXTRA_RESOLUTION, 0) == 0) 1280 else 1920
        val shortSide = if (longSide == 1280) 720 else 1080
        width = if (landscape) longSide else shortSide
        height = if (landscape) shortSide else longSide
        width = width / 2 * 2
        height = height / 2 * 2

        val fps = intent.getIntExtra(EXTRA_FPS, 30)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 8_000_000)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
            it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val inputSurface = encoder!!.createInputSurface()
        encoder!!.start()

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "CleanRec_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CleanRec")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Não foi possível criar arquivo de vídeo")
        outputFd = contentResolver.openFileDescriptor(outputUri!!, "w")?.fileDescriptor
            ?: error("Não foi possível abrir arquivo de vídeo")
        muxer = MediaMuxer(outputFd!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopRecording() }
        }, null)
        display = projection!!.createVirtualDisplay(
            "CleanRecDisplay", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
        )
        recording = true
        drainThread = Thread { drainVideo() }.also { it.start() }
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val codec = encoder ?: break
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) error("Formato do encoder mudou novamente")
                        videoTrack = muxer!!.addTrack(codec.outputFormat)
                        muxer!!.start()
                        muxerStarted = true
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            muxer!!.writeSampleData(videoTrack, buffer, info)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        } catch (t: Throwable) { android.util.Log.e("CleanRec", "Erro ao gravar", t) }
    }

    private fun stopRecording() {
        if (!recording && encoder == null && projection == null) {
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return
        }
        recording = false
        try { display?.release() } catch (_: Throwable) {}
        display = null
        try { encoder?.signalEndOfInputStream() } catch (_: Throwable) {}
        try { drainThread?.join(1500) } catch (_: Throwable) {}
        try { encoder?.stop() } catch (_: Throwable) {}
        try { encoder?.release() } catch (_: Throwable) {}
        encoder = null
        try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        muxerStarted = false
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try {
            outputUri?.let { uri ->
                val update = ContentValues()
                if (Build.VERSION.SDK_INT >= 29) update.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, update, null, null)
            }
        } catch (_: Throwable) {}
        outputUri = null
        outputFd = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(): Notification {
        val stopIntent = Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 8, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("CleanRec está gravando")
            .setContentText("Toque em Parar para finalizar o vídeo")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Parar", pending).build())
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Gravação CleanRec", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() { stopRecording(); super.onDestroy() }
}
