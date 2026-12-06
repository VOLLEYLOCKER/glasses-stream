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
class Recorder(private val ctx: Context, width: Int, height: Int, fps: Int) {
    private val w = width and 1.inv()
    private val h = height and 1.inv()
    private val codec: MediaCodec
    private val surface: Surface
    private val muxer: MediaMuxer
    private val uri: android.net.Uri
    private val pfd: android.os.ParcelFileDescriptor
    private val thread: Thread
    @Volatile private var finished = false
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

        thread = Thread { drain() }.apply { start() }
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
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    i >= 0 -> {
                        val buf = codec.getOutputBuffer(i)
                        if (buf != null && info.size > 0 && track >= 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (base < 0) base = info.presentationTimeUs
                            info.presentationTimeUs -= base
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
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

    fun write(bmp: Bitmap) {
        try {
            val c = surface.lockCanvas(null)
            c.drawBitmap(bmp, null, Rect(0, 0, w, h), null)
            surface.unlockCanvasAndPost(c)
        } catch (e: Throwable) {
        }
    }

    fun stop() {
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
