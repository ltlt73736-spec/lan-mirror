package com.sleepeveryday.lanmirror.net

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 把编码器产出的帧分发给所有已连接的客户端。
 * 关键点：config 帧（SPS/PPS）必须缓存，新客户端一上来先补发一份，
 * 否则 WebCodecs 解码器拿不到 description 会直接报 EncodingError。
 */
class FrameBroadcaster {

    interface Sink {
        fun onFrame(flag: Int, payload: ByteArray, off: Int, len: Int)
        fun close()
    }

    private val sinks = CopyOnWriteArrayList<Sink>()

    /** 最新的 config 帧，AVCC 格式 */
    @Volatile
    private var config: ByteArray? = null

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    /** 累计广播出去的帧数。服务定期把写进日志：判断编码器在后台还有没有在工作 */
    @Volatile
    var framesOut = 0L
        private set

    fun setConfig(data: ByteArray, w: Int, h: Int) {
        config = data
        width = w
        height = h
    }

    fun configFrame(): ByteArray? = config

    /** 新客户端注册时会立刻收到一次 config 补发 */
    fun register(sink: Sink) {
        config?.let { sink.onFrame(Protocol.FLAG_CONFIG, it, 0, it.size) }
        sinks.add(sink)
    }

    fun unregister(sink: Sink) {
        sinks.remove(sink)
        runCatching { sink.close() }
    }

    fun broadcast(flag: Int, payload: ByteArray, off: Int, len: Int) {
        framesOut++
        for (s in sinks) {
            try {
                s.onFrame(flag, payload, off, len)
            } catch (e: Exception) {
                unregister(s)
            }
        }
    }

    fun clientCount() = sinks.size

    fun closeAll() {
        for (s in sinks) runCatching { s.close() }
        sinks.clear()
    }
}
