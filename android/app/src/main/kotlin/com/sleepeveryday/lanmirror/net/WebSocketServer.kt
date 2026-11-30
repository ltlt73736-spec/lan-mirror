package com.sleepeveryday.lanmirror.net

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * 最小 RFC6455 实现，不引 OkHttp / Netty。
 * 只支持：握手、二进制帧、文本帧（服务端发）、close、ping/pong。
 * 不支持分片，够用了——我们发的每帧都是一个完整 WS 帧。
 *
 * 路径：
 *   /info     握手后服务端推一条 JSON，然后关闭
 *   /video    服务端 → 客户端，推 H.264
 *   /control  客户端 → 服务端，控制事件
 */
class WebSocketServer(
    private val port: Int,
    private val broadcaster: FrameBroadcaster,
    private val onControl: (ByteArray) -> Unit,
    private val infoProvider: () -> String,
    /** 有新客户端接入时回调：调用方借此让编码器立刻产一个 IDR */
    private val onClient: () -> Unit = {}
) {

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }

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
                    Thread({ handle(socket) }, "ws-conn").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Exception) {
            }
        }, "ws-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        broadcaster.closeAll()
    }

    private fun handle(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 1 shl 20
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val req = readHandshake(input) ?: return
            val path = req["__path"] ?: return
            val key = req["sec-websocket-key"] ?: return

            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
            )

            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "\r\n"
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()

            when (path) {
                "/info" -> {
                    writeText(output, infoProvider())
                    runCatching { socket.close() }
                }
                "/video" -> serveVideo(socket, input)
                "/control" -> serveControl(input)
                else -> runCatching { socket.close() }
            }
        } catch (_: Exception) {
            // 客户端断开是常态，不打日志刷屏
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveVideo(socket: Socket, input: InputStream) {
        val sink = WebSocketSink(socket)
        sink.start()
        // register 内部会先补一份 config 帧，否则新客户端解不出画面
        broadcaster.register(sink)
        // 再要一个 IDR：客户端多半是在流的中间接进来的，
        // 手上全是 P 帧、没有参考帧，不主动要关键帧就可能等很久都出不来画面
        onClient()
        try {
            while (running) {
                if (input.read() < 0) break
            }
        } catch (_: Exception) {
        } finally {
            broadcaster.unregister(sink)
        }
    }

    private fun serveControl(input: InputStream) {
        while (running) {
            val frame = readFrame(input) ?: break
            when (frame.first) {
                0x1, 0x2 -> onControl(frame.second)
                0x8 -> break
                0x9 -> { /* ping，忽略 */ }
                else -> { }
            }
        }
    }

    private fun readHandshake(input: InputStream): Map<String, String>? {
        val sb = StringBuilder(512)
        while (true) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            val n = sb.length
            if (n >= 4 &&
                sb[n - 4] == '\r' && sb[n - 3] == '\n' &&
                sb[n - 2] == '\r' && sb[n - 1] == '\n'
            ) break
            if (n > 8192) return null
        }

        val lines = sb.toString().split("\r\n")
        val map = HashMap<String, String>()
        val first = lines.firstOrNull() ?: return null
        // GET /video HTTP/1.1
        val parts = first.split(" ")
        if (parts.size >= 2) map["__path"] = parts[1].substringBefore('?')

        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                map[lines[i].substring(0, idx).trim().lowercase()] =
                    lines[i].substring(idx + 1).trim()
            }
        }
        return map
    }

    /** 返回 opcode to payload */
    private fun readFrame(input: InputStream): Pair<Int, ByteArray>? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()

        if (len == 126L) {
            val h = input.read()
            val l = input.read()
            if (h < 0 || l < 0) return null
            len = (((h shl 8) or l) and 0xFFFF).toLong()
        } else if (len == 127L) {
            len = 0
            for (i in 0 until 8) {
                val b = input.read()
                if (b < 0) return null
                len = (len shl 8) or b.toLong()
            }
        }

        if (len < 0 || len > 1_000_000) return null

        val mask = if (masked) {
            ByteArray(4).also { readFully(input, it) }
        } else null

        val payload = ByteArray(len.toInt())
        readFully(input, payload)
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return opcode to payload
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun writeText(output: OutputStream, text: String) {
        val data = text.toByteArray(Charsets.UTF_8)
        val head = when {
            data.size < 126 -> byteArrayOf(0x81.toByte(), data.size.toByte())
            else -> byteArrayOf(0x81.toByte(), 126.toByte(), (data.size ushr 8).toByte(), data.size.toByte())
        }
        output.write(head)
        output.write(data)
        output.flush()
    }
}
