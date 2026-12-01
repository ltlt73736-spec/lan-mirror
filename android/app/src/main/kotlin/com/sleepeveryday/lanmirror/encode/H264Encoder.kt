package com.sleepeveryday.lanmirror.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.sleepeveryday.lanmirror.net.Protocol
import java.nio.ByteBuffer

/**
 * MediaCodec Surface 模式硬编，带降级重试。
 *
 * 三个关键参数：COLOR_FormatSurface（GPU 直通）、CBR（滑动时码率不飙）、
 * KEY_LOW_LATENCY（API 30+，让编码器不攒帧）。
 *
 * 但这些参数**不是所有机型都吃**。华为 Kirin 上常见的情况是
 * 「1600 长边 + 60fps + LOW_LATENCY」直接 configure 失败，抛
 * MediaCodec.CodecException，整个投屏起不来、前台服务几秒后自己退掉。
 * 所以这里按「去低延迟 → 降帧率 → 降分辨率」的顺序退，全都失败才抛。
 */
class H264Encoder(
    private val targetWidth: Int,
    private val targetHeight: Int,
    private val bitrate: Int = 8_000_000,
    private val targetFps: Int = 60,
    private val onFrame: (flag: Int, data: ByteArray, off: Int, len: Int) -> Unit,
    private val onConfig: (ByteArray) -> Unit
) {

    companion object {
        private const val TAG = "lan-mirror"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    /** 实际生效的参数可能低于请求值，调用方必须用这三个去建 VirtualDisplay。 */
    var width = targetWidth
        private set
    var height = targetHeight
        private set
    var fps = targetFps
        private set
    var codecName: String = ""
        private set

    @Volatile
    lateinit var inputSurface: Surface
        private set

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var lastConfig: ByteArray? = null

    private data class Attempt(
        val w: Int,
        val h: Int,
        val fps: Int,
        val lowLatency: Boolean
    )

    fun start() {
        val attempts = listOf(
            Attempt(targetWidth, targetHeight, targetFps, lowLatency = true),
            Attempt(targetWidth, targetHeight, targetFps, lowLatency = false),
            Attempt(targetWidth, targetHeight, 30, lowLatency = false),
            Attempt(
                align8(targetWidth * 3 / 4),
                align8(targetHeight * 3 / 4),
                30,
                lowLatency = false
            )
        )

        val candidates = codecCandidates()
        val failures = StringBuilder()

        // 第一轮：只试硬件编码器，四档参数全退。
        // 硬件哪怕只肯接 3/4 分辨率，也比回到软件编码器跑全分辨率好——
        // 软件编码 720x1600@60 是实打实吃满 CPU 的，功耗高、还经常顶不到 60fps，
        // 顶不到的时候帧就在编码器里排队，表现就是「画面慢半拍」。
        for (name in candidates.hardware) {
            for (a in attempts) {
                if (tryStart(name, a, failures)) return
            }
        }

        // 第二轮：系统默认 + 软件编码器，也是四档全退。这就是改动之前的老路径，
        // 硬件完全不可用时行为不变（总比起不来强）。
        for (name in candidates.fallback) {
            for (a in attempts) {
                if (tryStart(name, a, failures)) return
            }
        }

        throw IllegalStateException("没有可用的 H.264 编码器$failures")
    }

    private fun tryStart(name: String?, a: Attempt, failures: StringBuilder): Boolean {
        return try {
            val c = configure(name, a)
            codec = c
            width = a.w
            height = a.h
            fps = a.fps
            running = true
            thread = Thread({ encodeLoop(c) }, "h264-encoder").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "编码器就绪：${c.name} ${a.w}x${a.h}@${a.fps} 低延迟=${a.lowLatency}")
            true
        } catch (t: Throwable) {
            failures.append("\n· ").append(name ?: "系统默认")
                .append(' ').append(a.w).append('x').append(a.h)
                .append('@').append(a.fps).append("：")
                .append(t.javaClass.simpleName).append(' ').append(t.message ?: "")
            Log.w(TAG, "编码器尝试失败 ${name ?: "默认"} ${a.w}x${a.h}@${a.fps}", t)
            false
        }
    }

    private fun configure(name: String?, a: Attempt): MediaCodec {
        val format = MediaFormat.createVideoFormat(MIME, a.w, a.h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, a.fps)
            // 1 秒一个 I 帧：掉线重连最多等 1 秒就能出画面
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // 这两项被个别编码器拒绝时不致命，吞掉继续
            runCatching {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
            }
            // 实时优先级：CPU 忙的时候先保编码线程，别让它排在后台任务后面等。
            // 0 = 实时（越小越优先），部分编码器不认这个 key，吞掉即可。
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            // 告诉编码器实际出帧速率（每帧的「期望耗时」），部分芯片据此压小内部缓冲
            runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, a.fps) }
            if (a.lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
        }

        val c = if (name == null) {
            MediaCodec.createEncoderByType(MIME)
        } else {
            MediaCodec.createByCodecName(name)
        }

        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = c.createInputSurface()
            c.start()
            codecName = c.name ?: (name ?: "系统默认")
            return c
        } catch (t: Throwable) {
            runCatching { c.release() }
            throw t
        }
    }

    /**
     * 编码器候选分成两组：硬件一组、兜底一组（系统默认 + 软件实现）。
     *
     * 之前是「系统默认 → 其余」，结果在这台机器（ELS-AN00 / Kirin 990 / Android 12）上，
     * 系统默认挑中的是 `c2.android.avc.encoder` —— Codec2 的**软件**编码器。
     * 720x1600@60 全走 CPU，实测就是它把手机顶到「高耗电」那一档：
     * 屏幕常亮 + 软件编码 60fps，两条都正好踩在 EMUI 的耗电判定上，
     * 于是切后台约一分钟进程就被 SIGKILL（日志里没有 onDestroy）。
     *
     * 硬件编码器（`OMX.hisi.*` 之类）功耗低一个数量级。它不一定接受这组分辨率，
     * 不接受就在 configure 里抛异常，循环继续试下一个候选、最后落到软件编码器，
     * 和改之前完全一致，不会把能用的投屏弄挂。
     */
    private class Candidates(val hardware: List<String>, val fallback: List<String?>)

    private fun codecCandidates(): Candidates {
        val hardware = ArrayList<String>()
        val software = ArrayList<String?>()
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    info.isEncoder &&
                        info.supportedTypes.any { it.equals(MIME, ignoreCase = true) } &&
                        // .secure 需要安全 surface，拿来投屏必然 configure 失败，直接跳过
                        !info.name.contains("secure", ignoreCase = true)
                }
                .forEach { info ->
                    if (isHardware(info)) hardware.add(info.name) else software.add(info.name)
                }
        }
        // null = 系统默认，排在软件实现之前：它本来就是老路径的第一次尝试
        return Candidates(hardware, listOf<String?>(null) + software)
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return info.isHardwareAccelerated
        // API 28 及以下没有现成标志，按名字判断：c2.android.* / OMX.google.* 都是软件实现
        val n = info.name.lowercase()
        return !(n.startsWith("c2.android") || n.startsWith("omx.google") || n.contains(".sw."))
    }

    private fun align8(v: Int): Int {
        val a = v and 0xFFFFFFF8.toInt()
        return if (a < 16) 16 else a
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
        if (arr.size > 4 && arr[0] == 0.toByte() && arr[1] == 0.toByte() &&
            arr[2] == 0.toByte() && arr[3] == 1.toByte()
        ) {
            off = 4
        } else if (arr.size > 3 && arr[0] == 0.toByte() && arr[1] == 0.toByte() &&
            arr[2] == 1.toByte()
        ) {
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
