package com.sleepeveryday.lanmirror.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import com.sleepeveryday.lanmirror.net.Protocol
import java.nio.ByteBuffer

/**
 * MediaCodec Surface 模式硬编。
 *
 * 三个不能省的参数：
 *  - COLOR_FormatSurface：走 GPU 直通，省掉一次 YUV 拷贝，延迟降一半
 *  - BITRATE_MODE_CBR：VBR 在滑动时会瞬间拉高码率导致卡顿
 *  - KEY_LOW_LATENCY（API 30+）：让编码器不攒帧，这是能不能做到 60fps 不卡的关键
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int = 8_000_000,
    private val fps: Int = 60,
    private val onFrame: (flag: Int, data: ByteArray, off: Int, len: Int) -> Unit,
    private val onConfig: (ByteArray) -> Unit
) {

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    @Volatile
    lateinit var inputSurface: Surface
        private set

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var lastConfig: ByteArray? = null

    fun start() {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // 1 秒一个 I 帧：掉线重连时最多等 1 秒就能出画面
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }

        val c = MediaCodec.createEncoderByType(MIME)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        running = true
        thread = Thread({ encodeLoop(c) }, "h264-encoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun encodeLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try {
                c.dequeueOutputBuffer(info, 10_000)
            } catch (e: IllegalStateException) {
                break
            }

            if (idx >= 0) {
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    val flag = when {
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> Protocol.FLAG_CONFIG
                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> Protocol.FLAG_KEY
                        else -> Protocol.FLAG_FRAME
                    }
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val raw = ByteArray(info.size)
                    buf.get(raw)

                    val avcc = Protocol.annexBToAvcc(raw, 0, raw.size)
                    if (flag == Protocol.FLAG_CONFIG) {
                        lastConfig = avcc
                        onConfig(avcc)
                    }
                    onFrame(flag, avcc, 0, avcc.size)
                }
                runCatching { c.releaseOutputBuffer(idx, false) }
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // 部分机型只有这里才吐 SPS/PPS，得兜住
                emitCsd(c)
            }
        }
    }

    private fun emitCsd(c: MediaCodec) {
        try {
            val fmt = c.outputFormat
            val csd0 = fmt.getByteBuffer("csd-0") ?: return
            val csd1 = fmt.getByteBuffer("csd-1")
            val parts = ArrayList<ByteArray>(2)
            parts.add(stripStartCode(csd0))
            csd1?.let { parts.add(stripStartCode(it)) }

            var total = 0
            for (p in parts) total += 4 + p.size
            val out = ByteArray(total)
            var pos = 0
            for (p in parts) {
                val n = p.size
                out[pos++] = (n ushr 24).toByte()
                out[pos++] = (n ushr 16).toByte()
                out[pos++] = (n ushr 8).toByte()
                out[pos++] = n.toByte()
                System.arraycopy(p, 0, out, pos, n)
                pos += n
            }
            lastConfig = out
            onConfig(out)
            onFrame(Protocol.FLAG_CONFIG, out, 0, out.size)
        } catch (_: Exception) {
        }
    }

    private fun stripStartCode(b: ByteBuffer): ByteArray {
        val dup = b.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        var off = 0
        if (arr.size > 4 && arr[0] == 0.toByte() && arr[1] == 0.toByte() && arr[2] == 0.toByte() && arr[3] == 1.toByte()) {
            off = 4
        } else if (arr.size > 3 && arr[0] == 0.toByte() && arr[1] == 0.toByte() && arr[2] == 1.toByte()) {
            off = 3
        }
        return if (off == 0) arr else arr.copyOfRange(off, arr.size)
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        runCatching {
            c.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
        }
    }

    fun stop() {
        running = false
        thread?.let { runCatching { it.join(600) } }
        thread = null
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
        runCatching { inputSurface.release() }
    }
}
