package com.sleepeveryday.lanmirror.net

import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 每个客户端一个独立发送线程 + 长度 3 的有界队列。
 *
 * 为什么不在广播线程里直接写 socket：只要有任何一个客户端网络卡住，写入会阻塞，
 * 编码循环就被拖死，所有人一起卡。队列满了就丢最旧的帧——宁可掉帧也不要累积延迟，
 * 最多糊到下一个 I 帧（1 秒内）恢复。
 */
abstract class QueuedSink(private val socket: Socket, private val tag: String) : FrameBroadcaster.Sink {

    @Volatile
    private var closed = false

    private val queue = ArrayBlockingQueue<ByteArray>(3)

    private var thread: Thread? = null

    protected val out: OutputStream = socket.getOutputStream()

    fun start() {
        thread = Thread({ pump() }, "sink-$tag").apply {
            isDaemon = true
            start()
        }
    }

    protected abstract fun writeOneFrame(data: ByteArray)

    /** data 已经是带 5 字节头的完整帧 */
    override fun onFrame(flag: Int, payload: ByteArray, off: Int, len: Int) {
        if (closed) return
        val data = Protocol.buildFrame(flag, payload, off, len)
        if (!queue.offer(data)) {
            queue.poll()
            queue.offer(data)
        }
    }

    private fun pump() {
        while (!closed) {
            val data = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue

            try {
                writeOneFrame(data)
            } catch (e: Exception) {
                close()
                break
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
        thread?.interrupt()
    }
}

/** 裸 TCP：整帧直接写，ffplay 能直接读 */
class RawSink(socket: Socket) : QueuedSink(socket, "raw") {
    override fun writeOneFrame(data: ByteArray) {
        out.write(data)
        out.flush()
    }
}

/**
 * WebSocket 二进制帧，服务端 → 客户端不加掩码。
 * payload 里装的仍然是 [4B len][1B flag][AVCC]，和裸 TCP 完全一致，
 * 这样客户端解析逻辑可以复用。
 */
class WebSocketSink(socket: Socket) : QueuedSink(socket, "ws") {

    override fun writeOneFrame(data: ByteArray) {
        val n = data.size
        val head: ByteArray
        val headLen: Int

        when {
            n < 126 -> {
                head = ByteArray(2)
                head[0] = 0x82.toByte()
                head[1] = n.toByte()
                headLen = 2
            }
            n <= 0xFFFF -> {
                head = ByteArray(4)
                head[0] = 0x82.toByte()
                head[1] = 126
                head[2] = (n ushr 8).toByte()
                head[3] = n.toByte()
                headLen = 4
            }
            else -> {
                head = ByteArray(10)
                head[0] = 0x82.toByte()
                head[1] = 127
                val l = n.toLong()
                for (i in 0 until 8) {
                    head[2 + i] = ((l ushr ((7 - i) * 8)) and 0xFF).toByte()
                }
                headLen = 10
            }
        }

        out.write(head, 0, headLen)
        out.write(data)
        out.flush()
    }
}
