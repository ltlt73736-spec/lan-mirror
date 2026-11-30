package com.sleepeveryday.lanmirror.net

import java.net.ServerSocket
import java.net.Socket

/**
 * 裸 TCP 视频端口。
 * 存在的理由只有一个：调试期可以直接
 *   ffplay -fflags nobuffer -flags low_delay -framedrop tcp://手机IP:27183
 * 一眼看出问题出在采集编码还是客户端解码。
 */
class RawVideoServer(
    private val port: Int,
    private val broadcaster: FrameBroadcaster,
    /** 有新客户端接入时回调：调用方借此让编码器立刻产一个 IDR */
    private val onClient: () -> Unit = {}
) {

    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    fun start() {
        running = true
        Thread({
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                server = ss
                while (running) {
                    val socket = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    socket.tcpNoDelay = true
                    socket.sendBufferSize = 1 shl 20
                    val sink = RawSink(socket)
                    sink.start()
                    broadcaster.register(sink)
                    // 先补 config，再要 IDR：顺序反过来的话 IDR 会排在 config 前，
                    // 客户端第一帧仍然缺 SPS/PPS
                    onClient()
                    Thread({
                        try {
                            // 阻塞读，客户端断开时返回 -1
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
            } catch (_: Exception) {
            }
        }, "raw-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }
}
