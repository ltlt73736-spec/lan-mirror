package com.sleepeveryday.lanmirror.net

import java.io.ByteArrayOutputStream

/**
 * 帧格式：[4B 大端长度][1B flag][payload]
 * payload 是 H.264 AVCC（每个 NAL 前置 4 字节长度），不是 Annex-B。
 * WebCodecs 的 VideoDecoder 只吃 AVCC，所以编码器输出后必须转换一次。
 */
object Protocol {

    const val VIDEO_PORT = 27183
    const val WS_PORT = 27184

    const val FLAG_CONFIG = 0
    const val FLAG_KEY = 1
    const val FLAG_FRAME = 2

    const val TYPE_MOVE = 0x01
    const val TYPE_DOWN = 0x02
    const val TYPE_UP = 0x03
    const val TYPE_SCROLL = 0x04
    const val TYPE_KEY = 0x05
    const val TYPE_BACK = 0x06
    const val TYPE_HOME = 0x07
    const val TYPE_RECENTS = 0x08
    const val TYPE_CLIPBOARD = 0x09

    /**
     * 让编码器立刻产一个 IDR。
     *
     * 手机端每秒才出一个 I 帧，丢一个 P 帧就要等一秒才有画面。
     * 桌面端发现「帧在到、但解不出东西」时发这条，把恢复压到两三帧。
     * 老版本桌面端不会发这个 type，这里加了也不影响它们。
     */
    const val TYPE_IDR = 0x0A

    /** 帧头，裸 TCP 和 WebSocket 共用一套 */
    fun buildFrame(flag: Int, payload: ByteArray, off: Int = 0, len: Int = payload.size): ByteArray {
        val out = ByteArray(5 + len)
        out[0] = (len ushr 24).toByte()
        out[1] = (len ushr 16).toByte()
        out[2] = (len ushr 8).toByte()
        out[3] = len.toByte()
        out[4] = flag.toByte()
        System.arraycopy(payload, off, out, 5, len)
        return out
    }

    /**
     * Annex-B -> AVCC。
     * 输入：00 00 00 01 [SPS] 00 00 00 01 [PPS] 00 00 00 01 [slice]
     * 输出：4B长度 [SPS] 4B长度 [PPS] 4B长度 [slice]
     */
    fun annexBToAvcc(src: ByteArray, off: Int, len: Int): ByteArray {
        val end = off + len
        val out = ByteArrayOutputStream(len + 16)
        val starts = ArrayList<Int>(8)

        var i = off
        while (i + 2 < end) {
            if (src[i] == 0.toByte() && src[i + 1] == 0.toByte()) {
                if (src[i + 2] == 1.toByte()) {
                    starts.add(i); i += 3; continue
                }
                if (i + 3 < end && src[i + 2] == 0.toByte() && src[i + 3] == 1.toByte()) {
                    starts.add(i); i += 4; continue
                }
            }
            i++
        }

        if (starts.isEmpty()) {
            // 没有起始码，说明已经是单个裸 NAL，直接加长度前缀
            writeNal(out, src, off, end)
            return out.toByteArray()
        }

        for (idx in starts.indices) {
            val scStart = starts[idx]
            val nalStart = if (src[scStart + 2] == 1.toByte()) scStart + 3 else scStart + 4
            val nalEnd = if (idx + 1 < starts.size) starts[idx + 1] else end
            if (nalEnd > nalStart) writeNal(out, src, nalStart, nalEnd)
        }
        return out.toByteArray()
    }

    private fun writeNal(out: ByteArrayOutputStream, src: ByteArray, start: Int, end: Int) {
        val n = end - start
        out.write((n ushr 24) and 0xFF)
        out.write((n ushr 16) and 0xFF)
        out.write((n ushr 8) and 0xFF)
        out.write(n and 0xFF)
        out.write(src, start, n)
    }

    data class Control(
        val type: Int,
        val x: Int,
        val y: Int,
        val a: Int,
        val b: Int,
        val text: String? = null
    )

    /** x/y 是归一化的 u16（0..65535），与分辨率解耦 */
    fun parseControl(buf: ByteArray): Control? {
        if (buf.isEmpty()) return null
        fun u8(p: Int) = buf[p].toInt() and 0xFF
        fun u16(p: Int) = (u8(p) shl 8) or u8(p + 1)

        return when (u8(0)) {
            TYPE_MOVE -> if (buf.size >= 5) Control(TYPE_MOVE, u16(1), u16(3), 0, 0) else null
            TYPE_DOWN, TYPE_UP ->
                if (buf.size >= 6) Control(u8(0), u16(2), u16(4), u8(1), 0) else null
            TYPE_SCROLL ->
                if (buf.size >= 6) Control(TYPE_SCROLL, u16(2), u16(4), buf[1].toInt(), 0) else null
            TYPE_KEY -> if (buf.size >= 6) {
                val kc = (u8(1) shl 24) or (u8(2) shl 16) or (u8(3) shl 8) or u8(4)
                Control(TYPE_KEY, 0, 0, kc, u8(5))
            } else null
            TYPE_BACK, TYPE_HOME, TYPE_RECENTS -> Control(u8(0), 0, 0, 0, 0)
            TYPE_IDR -> Control(TYPE_IDR, 0, 0, 0, 0)
            TYPE_CLIPBOARD ->
                if (buf.size > 1) Control(TYPE_CLIPBOARD, 0, 0, 0, 0, String(buf, 1, buf.size - 1, Charsets.UTF_8))
                else null
            else -> null
        }
    }
}
