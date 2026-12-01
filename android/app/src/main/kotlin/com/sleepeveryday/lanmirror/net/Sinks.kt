package com.sleepeveryday.lanmirror.net

import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 每个客户端一个独立发送线程 + 长度 **1** 的有界队列。
 *
 * 为什么不在广播线程里直接写 socket：只要有任何一个客户端网络卡住，写入会阻塞，
 * 编码循环就被拖死，所有人一起卡。
 *
 * 为什么长度是 1 而不是 3：队列里每多压一帧，画面上就多落后一帧。
 * 60fps 下 3 帧 = 50ms，看起来就是「手上的操作和画面差半拍」。
 * 长度 1 的含义是「正写着一帧，手上最多再攒最新的一帧」，
 * 网络稍微打嗝也不会把旧帧排成队一路放完 —— 宁可掉帧，不要延迟。
 * 掉帧会破坏参考链，所以溢出时通过 onOverflow 立刻向编码器要一个 IDR，
 * 通常一两帧之内画面就恢复了，不会花到下一秒。
 */
abstract class QueuedSink(
    private val socket: Socket,
    private val tag: String,
    /**
     * 队列溢出（丢了一帧）时回调。
     * 丢帧会打断 H.264 的参考链，客户端会一直花到下一个 IDR 为止 ——
     * 而编码器每秒才出一个 IDR，最坏要花 1 秒。所以丢帧时调用方应该立刻要一个 IDR。
     */
    private val onOverflow: (() -> Unit)? = null
) : FrameBroadcaster.Sink {

    @Volatile
    private var closed = false

    private val queue = ArrayBlockingQueue<ByteArray>(1)

    /** 上一次因为溢出而要关键帧的时间，用来限流（别一秒钟喊几十次） */
    @Volatile
    private var lastOverflowAt = 0L

    /**
     * 发送线程和保活线程共用同一个 OutputStream。
     * 两帧交错写入会让客户端解析错位（一帧里的半截被 ping 插进来），
     * 所以下笔之前必须先拿这把锁。
     */
    private val writeLock = Any()

    private var thread: Thread? = null
    private var kaThread: Thread? = null

    /** 已经写出去的帧数 / 字节数。断开时写进事件日志，能区分「一上来就不通」和「传着传着断」 */
    @Volatile
    var sentFrames = 0L
        private set

    @Volatile
    var sentBytes = 0L
        private set

    val aliveSeconds: Long
        get() = (System.currentTimeMillis() - startedAt) / 1000

    private val startedAt = System.currentTimeMillis()

    protected val out: OutputStream = socket.getOutputStream()

    fun start() {
        thread = Thread({ pump() }, "sink-$tag").apply {
            isDaemon = true
            start()
        }
    }

    protected abstract fun writeOneFrame(data: ByteArray)

    protected open val supportsKeepalive: Boolean
        get() = false

    protected open fun writeKeepalive() {}

    /** data 已经是带 5 字节头的完整帧 */
    override fun onFrame(flag: Int, payload: ByteArray, off: Int, len: Int) {
        if (closed) return
        val data = Protocol.buildFrame(flag, payload, off, len)
        if (!queue.offer(data)) {
            queue.poll()
            queue.offer(data)
            // 丢了一帧：参考链断了，立刻要一个 IDR 把画面救回来。
            // 限流 500ms —— 编码器出 IDR 也要几十毫秒，喊太频只会白烧 CPU。
            val hook = onOverflow
            if (hook != null) {
                val now = System.currentTimeMillis()
                if (now - lastOverflowAt > 500) {
                    lastOverflowAt = now
                    runCatching { hook.invoke() }
                }
            }
        }
    }

    /**
     * 每 intervalMs 发一个保活包。
     *
     * 为什么需要：H.264 只在画面**有变化**时才出帧。切到后台后手机屏幕静止，
     * 这条 TCP 上一个字节都不走，几十秒后 Wi-Fi 省电模式 / 路由器会话表 /
     * 厂商的后台网络策略都可能把「空闲连接」回收掉——从外面看就是「用着用着掉线」。
     * 桌面端也靠这个心跳判断链路是不是还活着（6 秒收不到任何字节就主动重连）。
     */
    fun startKeepalive(intervalMs: Long) {
        if (!supportsKeepalive || kaThread != null) return
        kaThread = Thread({
            while (!closed) {
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (closed) break
                try {
                    synchronized(writeLock) { writeKeepalive() }
                } catch (_: Exception) {
                    close()
                    break
                }
            }
        }, "sink-$tag-ka").apply {
            isDaemon = true
            start()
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
                synchronized(writeLock) { writeOneFrame(data) }
                sentFrames++
                sentBytes += data.size.toLong()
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
        kaThread?.interrupt()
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
class WebSocketSink(
    socket: Socket,
    onOverflow: (() -> Unit)? = null
) : QueuedSink(socket, "ws", onOverflow) {

    override val supportsKeepalive: Boolean
        get() = true

    /**
     * 两字节的 WS ping（FIN|opcode=0x9，长度 0）。
     * 客户端协议栈会自动回 pong，应用层（不管是我们自己的 Rust 还是网页）看不到它，
     * 唯一的作用就是让这条连接上一直有零星字节在走，不被当成空闲连接回收。
     */
    override fun writeKeepalive() {
        out.write(byteArrayOf(0x89.toByte(), 0x00))
        out.flush()
    }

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
