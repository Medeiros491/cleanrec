package br.com.cleanrec

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** Native H.264 + AAC screen recorder. Audio playback capture is subject to the source app's policy. */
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
        private const val AUDIO_RATE = 44100
        private const val AUDIO_CHANNELS = 2
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    @Volatile private var muxerStarted = false
    @Volatile private var recording = false
    @Volatile private var audioExpected = false
    @Volatile private var videoTrack = -1
    @Volatile private var audioTrack = -1
    private val muxerLock = Any()
    private var outputFd: FileDescriptor? = null
    private var outputUri: android.net.Uri? = null
    private var videoThread: Thread? = null
    private var audioInputThread: Thread? = null
    private var audioOutputThread: Thread? = null
    private var width = 1280
    private var height = 720
    // Normalize video presentation timestamps so MP4 starts at zero.
    private var firstVideoPtsUs: Long? = null
    private var lastVideoPtsUs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopRecording(); return START_NOT_STICKY }
        if (intent?.action == ACTION_START) {
            try { startRecording(intent) } catch (t: Throwable) {
                android.util.Log.e("CleanRec", "Falha ao iniciar", t)
                stopRecording()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        firstVideoPtsUs = null
        lastVideoPtsUs = 0L
        createNotificationChannel()
        val audioMode = intent.getIntExtra(EXTRA_AUDIO, 0)
        if (Build.VERSION.SDK_INT >= 29) {
            val type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                (if (audioMode == 2 || audioMode == 3) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            startForeground(NOTIFICATION_ID, notification(), type)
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
        width = (if (landscape) longSide else shortSide) / 2 * 2
        height = (if (landscape) shortSide else longSide) / 2 * 2

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (recording) stopRecording() }
        }, null)

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "CleanRec_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CleanRec")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Não foi possível criar o arquivo MP4")
        outputFd = contentResolver.openFileDescriptor(outputUri!!, "w")?.fileDescriptor
            ?: error("Não foi possível abrir o arquivo MP4")
        muxer = MediaMuxer(outputFd!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val fps = intent.getIntExtra(EXTRA_FPS, 30)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 8_000_000)
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
            it.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val inputSurface = videoEncoder!!.createInputSurface()
        videoEncoder!!.start()

        audioExpected = audioMode != 0
        if (audioExpected) {
            try { startAudioCapture(audioMode) }
            catch (t: Throwable) {
                android.util.Log.e("CleanRec", "Áudio indisponível; continuando com vídeo", t)
                releaseAudio()
                audioExpected = false
            }
        }

        display = projection!!.createVirtualDisplay(
            "CleanRecDisplay", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
        )
        recording = true
        videoThread = Thread { drainVideo() }.also { it.start() }
        if (audioExpected) {
            audioOutputThread = Thread { drainAudio() }.also { it.start() }
            audioInputThread = Thread { feedAudio() }.also { it.start() }
        }
    }

    private fun startAudioCapture(mode: Int) {
        check(Build.VERSION.SDK_INT >= 29) { "Captura de áudio interno exige Android 10 ou superior" }
        val projectionNow = projection ?: error("MediaProjection indisponível")
        val minBytes = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        require(minBytes > 0) { "Formato de áudio não suportado" }
        val bufferBytes = max(minBytes * 2, 16384)

        if (mode == 1 || mode == 3) {
            val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projectionNow)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            audioRecord = AudioRecord.Builder()
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
            check(audioRecord!!.state == AudioRecord.STATE_INITIALIZED) { "Não foi possível iniciar a captura interna" }
        }
        if (mode == 2 || mode == 3) {
            micRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(bufferBytes).build()
            check(micRecord!!.state == AudioRecord.STATE_INITIALIZED) { "Não foi possível iniciar o microfone" }
        }

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, AUDIO_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferBytes)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
            it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            it.start()
        }
        audioRecord?.startRecording()
        micRecord?.startRecording()
    }

    private fun maybeStartMuxer() {
        synchronized(muxerLock) {
            if (!muxerStarted && videoTrack >= 0 && (!audioExpected || audioTrack >= 0)) {
                muxer?.start()
                muxerStarted = true
            }
        }
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        try {
            while (recording || videoEncoder != null) {
                val codec = videoEncoder ?: break
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!recording) break
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) { videoTrack = muxer!!.addTrack(codec.outputFormat) }
                        maybeStartMuxer()
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            val sourcePtsUs = info.presentationTimeUs
                            val basePtsUs = firstVideoPtsUs ?: sourcePtsUs.also { firstVideoPtsUs = it }
                            val relativePtsUs = (sourcePtsUs - basePtsUs).coerceAtLeast(lastVideoPtsUs)
                            lastVideoPtsUs = relativePtsUs
                            // Do not pass the device-uptime timestamp through to MP4.
                            val relativeInfo = MediaCodec.BufferInfo().apply {
                                set(0, info.size, relativePtsUs, info.flags)
                            }
                            synchronized(muxerLock) { if (muxerStarted) muxer?.writeSampleData(videoTrack, buffer, relativeInfo) }
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (t: Throwable) { android.util.Log.e("CleanRec", "Erro na faixa de vídeo", t) }
    }

    private fun feedAudio() {
        val codec = audioEncoder ?: return
        val internal = audioRecord
        val microphone = micRecord
        val chunkSamples = 2048
        val internalData = ShortArray(chunkSamples)
        val micData = ShortArray(chunkSamples)
        var totalSamples = 0L
        try {
            while (recording) {
                val readA = internal?.read(internalData, 0, chunkSamples, AudioRecord.READ_NON_BLOCKING) ?: 0
                val readB = microphone?.read(micData, 0, chunkSamples, AudioRecord.READ_NON_BLOCKING) ?: 0
                val count = when {
                    internal != null && microphone != null -> max(readA, readB)
                    internal != null -> readA
                    else -> readB
                }
                if (count <= 0) { Thread.sleep(5); continue }
                val index = codec.dequeueInputBuffer(10_000)
                if (index < 0) continue
                val input = codec.getInputBuffer(index) ?: continue
                input.clear()
                val usable = min(count, input.capacity() / 2)
                for (i in 0 until usable) {
                    val sample = when {
                        internal != null && microphone != null -> {
                            val a = if (i < readA) internalData[i].toInt() else 0
                            val b = if (i < readB) micData[i].toInt() else 0
                            ((a + b) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        }
                        internal != null -> internalData[i]
                        else -> micData[i]
                    }
                    input.putShort(sample)
                }
                val pts = totalSamples * 1_000_000L / (AUDIO_RATE * AUDIO_CHANNELS)
                codec.queueInputBuffer(index, 0, usable * 2, pts, 0)
                totalSamples += usable
            }
            val eosIndex = codec.dequeueInputBuffer(100_000)
            if (eosIndex >= 0) codec.queueInputBuffer(eosIndex, 0, 0,
                totalSamples * 1_000_000L / (AUDIO_RATE * AUDIO_CHANNELS), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        } catch (t: Throwable) { android.util.Log.e("CleanRec", "Erro ao capturar áudio", t) }
    }

    private fun drainAudio() {
        val info = MediaCodec.BufferInfo()
        try {
            while (recording || audioEncoder != null) {
                val codec = audioEncoder ?: break
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!recording) break
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) { audioTrack = muxer!!.addTrack(codec.outputFormat) }
                        maybeStartMuxer()
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            synchronized(muxerLock) { if (muxerStarted) muxer?.writeSampleData(audioTrack, buffer, info) }
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (t: Throwable) { android.util.Log.e("CleanRec", "Erro na faixa de áudio", t) }
    }

    private fun releaseAudio() {
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        try { micRecord?.stop() } catch (_: Throwable) {}
        try { micRecord?.release() } catch (_: Throwable) {}
        micRecord = null
    }

    @Synchronized private fun stopRecording() {
        if (!recording && videoEncoder == null && projection == null) {
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return
        }
        recording = false
        try { display?.release() } catch (_: Throwable) {}
        display = null
        releaseAudio()
        try { audioInputThread?.join(700) } catch (_: Throwable) {}
        try { audioEncoder?.signalEndOfInputStream() } catch (_: Throwable) {}
        try { audioOutputThread?.join(1000) } catch (_: Throwable) {}
        try { videoEncoder?.signalEndOfInputStream() } catch (_: Throwable) {}
        try { videoThread?.join(1500) } catch (_: Throwable) {}
        try { audioEncoder?.stop() } catch (_: Throwable) {}
        try { audioEncoder?.release() } catch (_: Throwable) {}
        audioEncoder = null
        try { videoEncoder?.stop() } catch (_: Throwable) {}
        try { videoEncoder?.release() } catch (_: Throwable) {}
        videoEncoder = null
        synchronized(muxerLock) {
            try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            muxer = null; muxerStarted = false
        }
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try {
            outputUri?.let { uri ->
                val update = ContentValues()
                if (Build.VERSION.SDK_INT >= 29) update.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, update, null, null)
            }
        } catch (_: Throwable) {}
        outputUri = null; outputFd = null
        videoThread = null; audioInputThread = null; audioOutputThread = null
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

    override fun onDestroy() { if (recording || videoEncoder != null) stopRecording(); super.onDestroy() }
}
