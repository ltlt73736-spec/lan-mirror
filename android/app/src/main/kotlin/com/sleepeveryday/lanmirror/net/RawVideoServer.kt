package com.sleepeveryday.lanmirror.net

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 裸 TCP 视频端口（27183）。
 *
 * 存在的理由只有一个：调试期可以直接
 *   ffplay -fflags nobuffer -flags low_delay -framedrop tcp://手机IP:27183
 * 一眼看出问题出在采集编码还是客户端解码。
 *
 * 两个容易踩的坑（之前都踩过）：
 *  - `ServerSocket(port)` 的构造器内部就 bind 了，之后再设 reuseAddress 完全无效。
 *    上一个实例的端口还没释放时会直接 BindException，而且异常被吞掉，
 *    外面只看得到「端口不通」，服务却还活着。必须用未绑定构造器：set → bind。
 *  - accept 循环一旦抛出异常就会退出，此时若不关闭 socket，
 *    端口会一直占着但没人 accept，从外面看是 OPEN 却永远连不上。
 *    所以退出时一定要 close，让 [isListening] 变 false，由看门狗重建。
 */
class RawVideoServer(
    private val port: Int,
    private val broadcaster: FrameBroadcaster,
    /** 有新客户端接入时回调：调用方借此让编码器立刻产一个 IDR */
    private val onClient: () -> Unit = {},
    /** 状态变化回调（只在变化时调用，不做轮询） */
    private val onState: (String) -> Unit = {}
) {

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    /** 最近一次绑定失败的原因；null 表示没失败过 */
    @Volatile
    var listenError: String? = null
        private set

    val isListening: Boolean
        get() = server?.let { it.isBound && !it.isClosed } == true

    fun start() {
        if (running) return
        running = true
        listenError = null
        Thread({ acceptLoop() }, "raw-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    private fun acceptLoop() {
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 4)
            }
        } catch (e: Exception) {
            listenError = "${e.javaClass.simpleName}: ${e.message}"
            onState("✗ 视频端口 $port 绑定失败：$listenError")
            running = false
            return
        }

        server = ss
        onState("✓ 视频端口 $port 已监听")

        try {
            while (running) {
                val socket = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (running) {
                        onState("✗ 视频端口 accept 退出：${e.javaClass.simpleName}: ${e.message}")
                    }
                    break
                }

                runCatching {
                    socket.tcpNoDelay = true
                    // 和 WebSocket 侧同理：内核发送缓冲给太大就成了「延迟黑洞」，
                    // 上层丢帧丢不掉已经进了内核的数据。128KB 约十几帧，够用且不攒延迟。
                    socket.sendBufferSize = 128 * 1024
                    val sink = RawSink(socket)
                    sink.start()
                    // register 内部会先补一份 config，再要 IDR：
                    // 顺序反了的话 IDR 排在 config 前，客户端第一帧仍然缺 SPS/PPS
                    broadcaster.register(sink)
                    onClient()
                    watchDisconnect(socket, sink)
                }.onFailure {
                    onState("✗ 视频端口接入失败：${it.javaClass.simpleName}: ${it.message}")
                    runCatching { socket.close() }
                }
            }
        } finally {
            runCatching { ss.close() }
            if (server === ss) server = null
            if (running) onState("✗ 视频端口 $port 意外停止（accept 循环退出）")
        }
    }

    /** 阻塞读客户端 socket，断开时注销 sink；不这么做会一直往死连接里写 */
    private fun watchDisconnect(socket: Socket, sink: RawSink) {
        Thread({
            try {
                val inp = socket.getInputStream()
                while (running) {
                    if (inp.read() < 0) break
                }
            } catch (_: Exception) {
            } finally {
                broadcaster.unregister(sink)
            }
        }, "raw-watch").apply {
            isDaemon = true
            start()
        }
    }
}
