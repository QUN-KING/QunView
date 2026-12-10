package com.qunking.qunview

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.nio.ByteBuffer

/**
 * Saves an owner-started local MP4 from the already-authorized WebRTC screen frames.
 * It does not create a second MediaProjection or transmit the recording.
 */
class ScreenRecordingController(private val context: Context) : VideoSink {
    companion object {
        private const val TAG = "QunViewRecording"
        private const val MIME = "video/avc"
        private const val WIDTH = 720
        private const val HEIGHT = 1280
    }

    private val lock = Any()
    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var outputUri: Uri? = null
    private var outputDescriptor: ParcelFileDescriptor? = null
    private var videoTrack = -1
    private var muxerStarted = false
    private var colorFormat = 0
    private var lastPresentationTimeUs = 0L
    private var firstFrameTimestampNs = 0L
    @Volatile private var recording = false

    fun isRecording(): Boolean = recording

    fun start(): Boolean = synchronized(lock) {
        if (recording) return true
        try {
            val selected = selectEncoder() ?: throw IllegalStateException("This phone has no compatible H.264 screen-recording encoder.")
            colorFormat = selected.second
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "QunView-${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/QunView")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outputUri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Android could not create the recording file.")
            outputDescriptor = context.contentResolver.openFileDescriptor(outputUri!!, "w")
                ?: throw IllegalStateException("Android could not open the recording file.")
            muxer = MediaMuxer(outputDescriptor!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MIME, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createByCodecName(selected.first)
            encoder!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder!!.start()
            lastPresentationTimeUs = 0L
            firstFrameTimestampNs = 0L
            recording = true
            AuditHistory.record(context, "VIDEO_RECORDING_STARTED", "Local MP4 recording started")
            true
        } catch (error: Exception) {
            Log.e(TAG, "Could not start local screen recording", error)
            cleanup(deleteIncomplete = true)
            AuditHistory.record(context, "VIDEO_RECORDING_ERROR", error.message ?: "Could not start recording")
            false
        }
    }

    override fun onFrame(frame: VideoFrame) {
        synchronized(lock) {
            if (!recording) return
            val codec = encoder ?: return
            val i420 = try { frame.buffer.toI420() } catch (error: Exception) {
                Log.w(TAG, "Could not convert screen frame", error)
                return
            } ?: return
            try {
                val inputIndex = codec.dequeueInputBuffer(0)
                if (inputIndex >= 0) {
                    val input = codec.getInputBuffer(inputIndex)
                    if (input != null) {
                        input.clear()
                        val size = copyI420(i420, input, colorFormat)
                        if (firstFrameTimestampNs == 0L) firstFrameTimestampNs = frame.timestampNs
                        val pts = ((frame.timestampNs - firstFrameTimestampNs) / 1000L).coerceAtLeast(lastPresentationTimeUs + 1)
                        lastPresentationTimeUs = pts
                        codec.queueInputBuffer(inputIndex, 0, size, pts, 0)
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, 0, lastPresentationTimeUs + 1, 0)
                    }
                }
                drainEncoder(codec, false)
            } catch (error: Exception) {
                Log.e(TAG, "Screen recording frame failed", error)
                recording = false
                AuditHistory.record(context, "VIDEO_RECORDING_ERROR", error.message ?: "Recording frame failed")
            } finally {
                i420.release()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
        if (!recording && encoder == null) return@synchronized
        recording = false
        try {
            encoder?.let { codec ->
                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) codec.queueInputBuffer(inputIndex, 0, 0, lastPresentationTimeUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = System.currentTimeMillis() + 1500
                while (System.currentTimeMillis() < deadline) {
                    if (drainEncoder(codec, true)) break
                    Thread.sleep(10)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Recording finalization had a problem", error)
        } finally {
            val saved = cleanup(deleteIncomplete = false)
            AuditHistory.record(context, if (saved) "VIDEO_RECORDING_SAVED" else "VIDEO_RECORDING_INCOMPLETE",
                if (saved) "MP4 saved in Movies/QunView" else "No playable MP4 was finalized")
        }
        }
    }

    private fun selectEncoder(): Pair<String, Int>? {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in codecs) {
            if (!info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(MIME, true) }) continue
            val formats = info.getCapabilitiesForType(MIME).colorFormats
            val selected = when {
                formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                else -> 0
            }
            if (selected != 0) return info.name to selected
        }
        return null
    }

    private fun copyI420(frame: org.webrtc.VideoFrame.I420Buffer, output: ByteBuffer, format: Int): Int {
        val width = frame.width
        val height = frame.height
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val y = frame.dataY
        val u = frame.dataU
        val v = frame.dataV
        for (row in 0 until height) for (col in 0 until width) output.put(y.get(row * frame.strideY + col))
        if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
            for (row in 0 until chromaHeight) for (col in 0 until chromaWidth) output.put(u.get(row * frame.strideU + col))
            for (row in 0 until chromaHeight) for (col in 0 until chromaWidth) output.put(v.get(row * frame.strideV + col))
        } else {
            for (row in 0 until chromaHeight) for (col in 0 until chromaWidth) {
                output.put(u.get(row * frame.strideU + col))
                output.put(v.get(row * frame.strideV + col))
            }
        }
        return width * height + 2 * chromaWidth * chromaHeight
    }

    /** Returns true after an EOS output buffer has been consumed. */
    private fun drainEncoder(codec: MediaCodec, endOfStream: Boolean): Boolean {
        val info = MediaCodec.BufferInfo()
        var eos = false
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return eos
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) throw IllegalStateException("Encoder output format changed twice.")
                    videoTrack = muxer!!.addTrack(codec.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val encoded = codec.getOutputBuffer(index)
                    if (encoded != null && info.size > 0 && muxerStarted &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        muxer!!.writeSampleData(videoTrack, encoded, info)
                    }
                    eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(index, false)
                    if (eos) return true
                }
                else -> return eos
            }
        }
    }

    private fun cleanup(deleteIncomplete: Boolean): Boolean {
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null
        var finalized = muxerStarted
        try { if (muxerStarted) muxer?.stop() } catch (error: Exception) {
            finalized = false
            Log.w(TAG, "MP4 muxer could not finalize the recording", error)
        }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        muxerStarted = false
        try { outputDescriptor?.close() } catch (_: Exception) {}
        outputDescriptor = null
        val uri = outputUri
        outputUri = null
        if (uri != null) {
            if (deleteIncomplete || !finalized) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            } else if (Build.VERSION.SDK_INT >= 29) {
                try {
                    context.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }, null, null)
                } catch (_: Exception) { finalized = false }
            }
        }
        return finalized && !deleteIncomplete
    }
}