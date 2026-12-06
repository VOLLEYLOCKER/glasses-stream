package com.volleylocker.glassesstream

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface

/** Пише картинки (Bitmap) у MP4 (H.264) в Movies/GlassesStream. Без звуку. */
class Recorder(private val ctx: Context, width: Int, height: Int, fps: Int, private val withAudio: Boolean, private val glassesMic: Boolean) {
    private val w = width and 1.inv()
    private val h = height and 1.inv()
    private val codec: MediaCodec
    private val surface: Surface
    private val muxer: MediaMuxer
    private val uri: android.net.Uri
    private val pfd: android.os.ParcelFileDescriptor
    private val thread: Thread
    @Volatile private var finished = false
    private val base0 = System.nanoTime() / 1000
    private val lock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxStarted = false
    @Volatile private var audioRunning = false
    private var audioRecord: android.media.AudioRecord? = null
    private var audioCodec: MediaCodec? = null
    private var audioThread: Thread? = null
    val name: String

    init {
        name = "glasses_" + System.currentTimeMillis() + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/GlassesStream")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Не вдалося створити файл")
        pfd = ctx.contentResolver.openFileDescriptor(uri, "w")
            ?: throw IllegalStateException("Не вдалося відкрити файл")
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()

        if (withAudio) startAudio()
        thread = Thread { drain() }.apply { start() }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startAudio() {
        try {
            val rate = 44100
            val minBuf = android.media.AudioRecord.getMinBufferSize(
                rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
            val rec = android.media.AudioRecord(
                (if (glassesMic) android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION else android.media.MediaRecorder.AudioSource.MIC), rate,
                android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 4)
            if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) { rec.release(); return }
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            ac.start()
            audioRecord = rec
            audioCodec = ac
            audioRunning = true
            rec.startRecording()
            audioThread = Thread { audioLoop(rec, ac) }.apply { start() }
        } catch (e: Throwable) {
            audioRunning = false
            audioRecord = null
            audioCodec = null
        }
    }

    private fun maybeStartMuxer() {
        synchronized(lock) {
            if (muxStarted) return
            if (videoTrack >= 0 && (audioCodec == null || audioTrack >= 0)) {
                muxer.start()
                muxStarted = true
                lock.notifyAll()
            }
        }
    }

    private fun audioLoop(rec: android.media.AudioRecord, ac: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(4096)
        var eosSent = false
        try {
            while (true) {
                if (!eosSent) {
                    val ii = ac.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = ac.getInputBuffer(ii)!!
                        if (audioRunning) {
                            val n = rec.read(pcm, 0, minOf(pcm.size, ib.capacity()))
                            val pts = System.nanoTime() / 1000 - base0
                            if (n > 0) {
                                ib.clear(); ib.put(pcm, 0, n)
                                ac.queueInputBuffer(ii, 0, n, pts, 0)
                            } else ac.queueInputBuffer(ii, 0, 0, pts, 0)
                        } else {
                            ac.queueInputBuffer(ii, 0, 0, System.nanoTime() / 1000 - base0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        }
                    }
                }
                val oi = ac.dequeueOutputBuffer(info, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(lock) { audioTrack = muxer.addTrack(ac.outputFormat) }
                        maybeStartMuxer()
                    }
                    oi >= 0 -> {
                        val buf = ac.getOutputBuffer(oi)
                        if (buf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            synchronized(lock) {
                                while (!muxStarted && !finished) lock.wait(50)
                                if (muxStarted) {
                                    buf.position(info.offset); buf.limit(info.offset + info.size)
                                    muxer.writeSampleData(audioTrack, buf, info)
                                }
                            }
                        }
                        ac.releaseOutputBuffer(oi, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        } catch (e: Throwable) {
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var track = -1
        var base = -1L
        try {
            while (true) {
                val i = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(lock) { videoTrack = muxer.addTrack(codec.outputFormat) }
                        track = videoTrack
                        maybeStartMuxer()
                    }
                    i >= 0 -> {
                        val buf = codec.getOutputBuffer(i)
                        if (buf != null && info.size > 0 && track >= 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (base < 0) base = info.presentationTimeUs
                            // відео та звук на одній шкалі часу: від старту запису
                            info.presentationTimeUs = (info.presentationTimeUs - base) +
                                (firstVideoOffset(base))
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            synchronized(lock) {
                                while (!muxStarted && !finished) lock.wait(50)
                                if (muxStarted) muxer.writeSampleData(track, buf, info)
                            }
                        }
                        codec.releaseOutputBuffer(i, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        } catch (e: Throwable) {
            // запис перервано
        } finally {
            finished = true
        }
    }

    private var vOffset = -1L
    private fun firstVideoOffset(base: Long): Long {
        if (vOffset < 0) vOffset = maxOf(0L, base / 1 - base0).let { 0L } // відео стартує з 0
        return vOffset
    }

    fun write(bmp: Bitmap) {
        try {
            val c = surface.lockCanvas(null)
            c.drawBitmap(bmp, null, Rect(0, 0, w, h), null)
            surface.unlockCanvasAndPost(c)
        } catch (e: Throwable) {
        }
    }

    fun stop() {
        audioRunning = false
        audioThread?.join(3000)
        try { audioRecord?.stop(); audioRecord?.release() } catch (e: Throwable) { }
        try { audioCodec?.stop(); audioCodec?.release() } catch (e: Throwable) { }
        try { codec.signalEndOfInputStream() } catch (e: Throwable) { }
        thread.join(3000)
        try { muxer.stop() } catch (e: Throwable) { }
        try { muxer.release() } catch (e: Throwable) { }
        try { codec.stop(); codec.release() } catch (e: Throwable) { }
        try { surface.release() } catch (e: Throwable) { }
        try { pfd.close() } catch (e: Throwable) { }
        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, v, null, null)
    }
}
