package com.sleepeveryday.lanmirror.net

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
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
    private val onClient: () -> Unit = {},
    /** 发送队列溢出（丢了帧）时回调：调用方借此补一个 IDR，别让画面花到下一秒 */
    private val onStarved: () -> Unit = {},
    /** 状态变化回调（只在变化时调用，不做轮询） */
    private val onState: (String) -> Unit = {},
    /**
     * 控制连接断开时回调。
     * 桌面端现在是「按下就落指、松开才抬指」，要是拖到一半那边崩了/被杀了，
     * 手机上会留下一根永远按着的手指；这个回调就是用来收笔的。
     */
    private val onControlEnd: () -> Unit = {}
) {

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /**
         * 握手超时。没有它，一个半开连接（手机被冻结、Wi-Fi 断了但没收到 FIN）
         * 就能把一个连接线程永久卡在 read 上；桌面端每 700ms 重试一次，
         * 几十秒就能堆出几十个僵尸线程，最后连 accept 都排不上队。
         */
        private const val HANDSHAKE_TIMEOUT_MS = 5000

        /** 视频连接的保活间隔：手机端主动发 ping */
        private const val KEEPALIVE_MS = 2000L
    }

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
        Thread({ acceptLoop() }, "ws-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        // 这里刻意不调 broadcaster.closeAll()：看门狗重建监听时会把
        // 已经连着的视频客户端一起踢掉，那正是我们要避免的掉线。
        // 会话级的清理由 MirrorService.onDestroy() 统一做。
    }

    private fun acceptLoop() {
        // 同 RawVideoServer：必须用未绑定构造器，先 set 再 bind，
        // 否则 reuseAddress 形同虚设，重启服务时经常 BindException
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 4)
            }
        } catch (e: Exception) {
            listenError = "${e.javaClass.simpleName}: ${e.message}"
            onState("✗ 控制端口 $port 绑定失败：$listenError")
            running = false
            return
        }

        server = ss
        onState("✓ 控制端口 $port 已监听")

        try {
            while (running) {
                val socket = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (running) {
                        onState("✗ 控制端口 accept 退出：${e.javaClass.simpleName}: ${e.message}")
                    }
                    break
                }
                Thread({ handle(socket) }, "ws-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        } finally {
            runCatching { ss.close() }
            if (server === ss) server = null
            if (running) onState("✗ 控制端口 $port 意外停止（accept 循环退出）")
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            // 发送缓冲别给太大。原来给了 1MB，按 8Mbps 算等于让内核替我们攒了 **1 秒**的
            // 画面 —— 网络稍微慢一点，这些数据就排着队往外送，而我们在上层丢帧根本
            // 丢不掉它们，表现就是「延迟越积越大，切个画面要等一两秒才跟上」。
            // 128KB ≈ 十几帧的余量，够吸收突发、又不至于攒出可感知的延迟：
            // 写满就阻塞发送线程，上层队列（长度 1）立刻把旧帧丢掉。
            socket.sendBufferSize = 128 * 1024
            // 只卡握手阶段：客户端连上后必须在 5 秒内把 HTTP 请求发完，
            // 否则视为半开连接直接丢弃，免得线程被永久占住
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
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

            // 握手完成，恢复成阻塞读：视频/控制连接是长连接，靠对端关闭来退出
            socket.soTimeout = 0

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
            // 客户端断开、握手超时都是常态，不打日志刷屏
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveVideo(socket: Socket, input: InputStream) {
        val peer = peerOf(socket)
        val sink = WebSocketSink(socket, onOverflow = { onStarved() })
        sink.start()
        // 静止画面下编码器不出帧，这条连接会长时间没有字节。
        // 每 2 秒一个 ping 把「空闲」这件事消除掉，同时给桌面端一个存活信号。
        sink.startKeepalive(KEEPALIVE_MS)
        // register 内部会先补一份 config 帧，否则新客户端解不出画面
        broadcaster.register(sink)
        // 再要一个 IDR：客户端多半是在流的中间接进来的，
        // 手上全是 P 帧、没有参考帧，不主动要关键帧就可能等很久都出不来画面
        onClient()
        onState("视频客户端接入 $peer（共 ${broadcaster.clientCount()} 路）")
        try {
            while (running) {
                if (input.read() < 0) break
            }
        } catch (_: Exception) {
        } finally {
            broadcaster.unregister(sink)
            // 这条日志是判「谁先断」的关键：几帧就断 = 一接上就没通；
            // 传了几百帧才断 = 后台被系统掐了网络或被冻结
            onState(
                "视频客户端断开 $peer：存活 ${sink.aliveSeconds} 秒 / " +
                    "发出 ${sink.sentFrames} 帧 / ${mb(sink.sentBytes)}"
            )
        }
    }

    private fun peerOf(socket: Socket): String =
        runCatching { socket.inetAddress?.hostAddress ?: "?" }.getOrDefault("?")

    private fun mb(bytes: Long): String =
        String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)

    private fun serveControl(input: InputStream) {
        try {
            while (running) {
                val frame = readFrame(input) ?: break
                when (frame.first) {
                    0x1, 0x2 -> onControl(frame.second)
                    0x8 -> break
                    0x9 -> { /* ping，忽略 */ }
                    else -> { }
                }
            }
        } finally {
            // 断线时把注入端还没抬起来的手指收掉，不然手机上会一直「按着」
            runCatching { onControlEnd() }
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
