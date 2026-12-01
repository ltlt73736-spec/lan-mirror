package com.sleepeveryday.lanmirror

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.sleepeveryday.lanmirror.capture.ScreenCapturer
import com.sleepeveryday.lanmirror.encode.H264Encoder
import com.sleepeveryday.lanmirror.input.GestureInjector
import com.sleepeveryday.lanmirror.input.RemoteInputService
import com.sleepeveryday.lanmirror.net.FrameBroadcaster
import com.sleepeveryday.lanmirror.net.Protocol
import com.sleepeveryday.lanmirror.net.RawVideoServer
import com.sleepeveryday.lanmirror.net.WebSocketServer

class MirrorService : Service() {

    companion object {
        private const val CHANNEL_ID = "mirror"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.sleepeveryday.lanmirror.START"
        const val ACTION_STOP = "com.sleepeveryday.lanmirror.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        /** 服务是否在运行（端口在听） */
        @Volatile
        var running = false
            private set

        /** 采集链路是否还有效。投影被系统收回后变 false，但服务与端口继续存在 */
        @Volatile
        var projectionAlive = false
            private set

        /** 最近一次失败/结束的原因，首页直接显示，不用 adb 也能看到 */
        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        var videoListening = false
            private set

        @Volatile
        var wsListening = false
            private set
    }

    private var encoder: H264Encoder? = null
    private var capturer: ScreenCapturer? = null
    private var rawServer: RawVideoServer? = null
    private var wsServer: WebSocketServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    /** 关掉 Wi-Fi 省电：投屏是单向上行，不锁的话无线会周期性睡下去，卡 1 秒左右 */
    private var wifiLock: WifiManager.WifiLock? = null

    private val broadcaster = FrameBroadcaster()
    private val injector = GestureInjector()

    private var encW = 0
    private var encH = 0
    private var physW = 0
    private var physH = 0

    private var userStopped = false
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var tick = 0
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                userStopped = false
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
                EventLog.log(this, "收到 START（resultCode=$code，running=$running，投影=$projectionAlive）")
                if (data != null) {
                    try {
                        startMirroring(code, data)
                    } catch (e: Throwable) {
                        // 抓到 Throwable 而不是 Exception：华为 ROM 上有些失败是
                        // NoSuchMethodError / ExceptionInInitializerError 这类 Error。
                        CrashLog.record(this, e, "启动投屏")
                        lastError = describe(e)
                        EventLog.log(this, "启动失败：${describe(e)}")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            ACTION_STOP -> {
                EventLog.log(this, "收到 STOP（用户点停止）")
                userStopped = true
                stopSelf()
            }
            else -> EventLog.log(this, "收到未知 intent：${intent?.action}（flags=$flags startId=$startId）")
        }
        // 不能用 START_STICKY：服务被杀后系统用 null intent 把它拉起来，
        // 新实例既没有 projection token 又没调过 startForeground()，
        // 5 秒内会被系统判为「没进入前台」直接杀掉，日志里只看到反复重启
        return START_NOT_STICKY
    }

    private fun startMirroring(resultCode: Int, data: Intent) {
        // 服务还在、只是投影被系统收回：只重建采集链路，端口一律不动，
        // 这样桌面端不用重连，重新授权后画面直接接上
        if (running) {
            EventLog.log(this, "服务已在运行，仅重建采集链路")
            teardownCapture()
            try {
                setupCapture(resultCode, data)
                lastError = null
            } catch (e: Throwable) {
                lastError = describe(e)
                EventLog.log(this, "重建采集失败：${describe(e)}")
            }
            refreshNotification()
            return
        }

        lastError = null

        // 第一件事必须是立起前台服务，两个硬约束都指向这里：
        //  1) Android 14 起，getMediaProjection() 要求进程里已经存在 type=mediaProjection
        //     的前台服务，否则抛 SecurityException；
        //  2) startForegroundService() 之后 5 秒内必须调用 startForeground()，
        //     否则系统抛 RemoteServiceException 直接杀进程（表现就是点按钮闪退）。
        startForegroundNow()
        acquireWakeLock()
        logGuardState()

        running = true
        EventLog.log(this, "前台通知已建立")

        // 端口先起来：即使采集要等一会儿，桌面端也能先连上
        startServers()
        startWatchdog()
        setupCapture(resultCode, data)

        EventLog.log(this, "服务就绪：视频 ${Protocol.VIDEO_PORT} / 控制 ${Protocol.WS_PORT}")
        refreshNotification()
    }

    // ---------------------------------------------------------------- 采集

    private fun setupCapture(resultCode: Int, data: Intent) {
        val cap = ScreenCapturer(this)
        capturer = cap
        cap.onStopped = { onProjectionStopped("系统收回投影") }

        val (pw, ph) = cap.physicalSize()
        physW = pw
        physH = ph
        val (w, h) = ScreenCapturer.fitEncodingSize(pw, ph)
        encW = w
        encH = h
        EventLog.log(this, "屏幕 ${pw}x${ph} → 请求编码 ${w}x${h}")

        val enc = H264Encoder(
            targetWidth = w,
            targetHeight = h,
            onFrame = { flag, bytes, off, len ->
                broadcaster.broadcast(flag, bytes, off, len)
            },
            // 引用属性而非构造参数：编码器可能降级到更小的尺寸
            onConfig = { cfg -> broadcaster.setConfig(cfg, encW, encH) }
        )
        enc.start()
        encoder = enc

        // 用编码器实际接受的分辨率建 VirtualDisplay，不能再拿请求值——
        // 降级之后两者不一致，VirtualDisplay 会按错误尺寸缩放，画面会变形。
        encW = enc.width
        encH = enc.height
        EventLog.log(this, "编码器 ${enc.codecName} → 实际 ${encW}x${encH}@${enc.fps}")

        cap.obtainProjection(resultCode, data)
        cap.start(enc.inputSurface, encW, encH)
        projectionAlive = true
        // 主动要一帧 IDR：编码器刚起来时可能先吐一串 P 帧，
        // 客户端这时候连上来会一帧都解不出
        enc.requestKeyFrame()
        EventLog.log(this, "VirtualDisplay 已建立，投影就绪")
    }

    private fun teardownCapture() {
        projectionAlive = false
        runCatching { capturer?.release() }
        capturer = null
        runCatching { encoder?.stop() }
        encoder = null
    }

    /**
     * 投影被系统收回（锁屏、状态栏里点了停止、ROM 在后台冻结等）。
     *
     * 这里**不能** stopSelf()。之前就是在这里自杀，于是端口跟着消失，
     * 表现成「切到后台一会儿，电脑端彻底连不上」。现在只拆采集，
     * 端口和通知都保留，重新授权后画面立刻接回来，桌面端全程不掉线。
     */
    private fun onProjectionStopped(reason: String) {
        if (!projectionAlive) return
        projectionAlive = false
        EventLog.log(this, "投影停止：$reason")
        lastError = "投影被系统停止（$reason）。端口仍在监听，点「开始投屏」重新授权即可恢复画面。"
        teardownCapture()
        refreshNotification()
    }

    // ---------------------------------------------------------------- 端口

    private fun startServers() {
        if (rawServer == null) {
            rawServer = RawVideoServer(
                port = Protocol.VIDEO_PORT,
                broadcaster = broadcaster,
                onClient = {
                    EventLog.log(this, "裸 TCP 客户端接入（${Protocol.VIDEO_PORT} 调试口）")
                    encoder?.requestKeyFrame()
                },
                onState = { msg -> EventLog.log(this, msg) }
            )
        }
        rawServer?.start()

        if (wsServer == null) {
            wsServer = WebSocketServer(
                port = Protocol.WS_PORT,
                broadcaster = broadcaster,
                onControl = ::handleControl,
                infoProvider = ::infoJson,
                // 接入/断开的日志由 WebSocketServer 自己写：那边才知道对端 IP、
                // 存活秒数和发出帧数，这几个数字正是判「谁先断」的证据
                onClient = { encoder?.requestKeyFrame() },
                // 网络跟不上、发送队列丢了一帧：参考链断了，立刻补一个 IDR。
                // 不补的话客户端会一直花到编码器下一个每秒一次的 I 帧。
                onStarved = { encoder?.requestKeyFrame() },
                // 桌面端断开：把「按下还没抬起」的那根手指收掉
                onControlEnd = { injector.reset() },
                onState = { msg -> EventLog.log(this, msg) }
            )
        }
        wsServer?.start()

        registerNetworkWatcher()
        registerScreenWatcher()
    }

    /**
     * 看门狗：每 3 秒检查端口还在不在听，顺带写一次心跳。
     *
     * 端口会「莫名其妙消失」的原因有好几种（accept 线程异常退出、
     * 绑定时被上一个实例占着、网络切换导致 socket 失效），
     * 逐一定性成本很高。既然都能用「重新 bind 一次」修好，就先自愈，
     * 同时把过程写进事件日志。
     */
    private fun startWatchdog() {
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 3000)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return

            EventLog.beat(this@MirrorService)
            ensureScreenLock("看门狗")
            healServers()

            // 每 30 秒留一条体检记录。后台断流到底是「根本没在出帧」（屏幕灭了/被冻结）
            // 还是「出帧了但发不出去」（网络被掐），看这三个数字就分得清。
            tick++
            if (tick % 10 == 0) {
                EventLog.log(
                    this@MirrorService,
                    "体检：客户端 ${broadcaster.clientCount()} 路 · 累计 ${broadcaster.framesOut} 帧 · " +
                        "屏幕锁=${wakeLock?.isHeld == true} · 投影=$projectionAlive"
                )
            }
            // 连续跑够 5 分钟没被杀，就把首页那条「上次被杀」的红字撤掉——
            // 后台权限设好之后一直红着，会让人以为还没修好
            if (tick == 100) EventLog.clearAbnormal(this@MirrorService)

            val v = rawServer?.isListening == true
            val w = wsServer?.isListening == true
            if (v != videoListening || w != wsListening) {
                EventLog.log(this@MirrorService, "端口状态变化：视频=$v 控制=$w")
                videoListening = v
                wsListening = w
                refreshNotification()
            }
            handler.postDelayed(this, 3000)
        }
    }

    private fun healServers() {
        val raw = rawServer
        if (raw != null && !raw.isListening) {
            EventLog.log(this, "看门狗：视频端口不在监听（${raw.listenError ?: "原因未知"}），重建")
            raw.stop()
            raw.start()
        }
        val ws = wsServer
        if (ws != null && !ws.isListening) {
            EventLog.log(this, "看门狗：控制端口不在监听（${ws.listenError ?: "原因未知"}），重建")
            ws.stop()
            ws.start()
        }
    }

    /**
     * 网络一旦重新可用（Wi-Fi 重连、从休眠中恢复），立刻补一次自检。
     * 这是「切后台再回来端口没了」最可能的触发点：网络栈重建后，
     * 旧的监听 socket 已经不在了。
     */
    private fun registerNetworkWatcher() {
        if (netCallback != null) return
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    EventLog.log(this@MirrorService, "网络可用：$network")
                    handler.postDelayed({ if (running) healServers() }, 1200)
                }

                override fun onLost(network: Network) {
                    EventLog.log(this@MirrorService, "网络断开：$network")
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            netCallback = cb
        }.onFailure {
            EventLog.log(this, "注册网络监听失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun unregisterNetworkWatcher() {
        val cb = netCallback ?: return
        netCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        }
    }

    // ------------------------------------------------------- 屏幕状态 / 防冻结

    /**
     * 盯亮屏、熄屏事件。
     *
     * 为什么必须单独盯：Android 12 上熄屏**不会**停掉 MediaProjection
     * （那是 Android 15 QPR1 之后才有的事），所以日志里根本看不到「投影停止」，
     * 但 VirtualDisplay 从此不再出新帧——桌面端表现成「画面卡住 / 掉线」。
     * 把亮熄屏写进日志，才能把「ROM 冻结进程」和「屏幕灭了」这两种
     * 完全不同的原因一次分开，不至于继续盲猜。
     */
    private fun registerScreenWatcher() {
        if (screenReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        EventLog.log(this@MirrorService, "屏幕熄灭（投影未停，但可能不再出新帧）")
                        handler.postDelayed({ ensureScreenLock("息屏之后") }, 800)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        EventLog.log(this@MirrorService, "屏幕点亮")
                        ensureScreenLock("亮屏之后")
                    }
                    Intent.ACTION_USER_PRESENT -> EventLog.log(this@MirrorService, "已解锁")
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(r, filter)
            }
        }.isSuccess
        if (ok) {
            screenReceiver = r
        } else {
            EventLog.log(this, "注册屏幕状态监听失败（不影响投屏）")
        }
    }

    private fun unregisterScreenWatcher() {
        val r = screenReceiver ?: return
        screenReceiver = null
        runCatching { unregisterReceiver(r) }
    }

    /** 屏幕锁是「后台还有没有画面」的命根子，一旦被 ROM 收走，后面全白搭 */
    private fun ensureScreenLock(reason: String) {
        val wl = wakeLock ?: return
        if (wl.isHeld) return
        val ok = runCatching { wl.acquire() }.isSuccess
        EventLog.log(
            this,
            "屏幕锁已失效，重新获取（$reason）：${if (ok && wl.isHeld) "成功" else "失败"}"
        )
    }

    /**
     * 启动时把「防后台清理」几道闸门的状态写进日志。
     * 这几项全靠用户手动设置，不记下来，事后永远不知道当时到底开没开。
     */
    private fun logGuardState() {
        val pm = getSystemService(PowerManager::class.java)
        val exempt = runCatching {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                pm.isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
        val acc = RemoteInputService.instance != null
        EventLog.log(
            this,
            "防护：电池白名单=${if (exempt) "已加入" else "未加入（后台易被冻结）"} · " +
                "无障碍=${if (acc) "已开启" else "未开启"} · 屏幕锁=${wakeLock?.isHeld == true}"
        )
    }

    // ---------------------------------------------------------------- 通知

    private fun buildNotification(): Notification {
        // 注意：startForeground() 那一刻 running 还是 false，所以这里不能
        // 用「!running → 已停止」，否则启动瞬间通知会显示成已停止。
        val text = when {
            !running -> "正在启动…"
            !projectionAlive -> "端口在监听，投影未就绪（点开 App 授权）"
            else -> "视频 ${Protocol.VIDEO_PORT} / 控制 ${Protocol.WS_PORT} · 画面正常"
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
        }
    }

    private fun startForegroundNow() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun refreshNotification() {
        if (!running) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    /** 压成一行给首页显示；完整堆栈由 CrashLog 落盘。 */
    private fun describe(e: Throwable): String {
        val msg = e.message?.replace('\n', ' ')?.take(200) ?: ""
        return "${e.javaClass.simpleName}: $msg"
    }

    /**
     * 三把锁，都是为了「App 进后台不断线」：
     *
     * - `wakeLock`（SCREEN_DIM_WAKE_LOCK）：让屏幕**不熄灭**。这是关键——
     *   Android 15 QPR1 起，设备锁屏会让系统直接停掉 MediaProjection；
     *   屏幕一黑，投屏就等于结束了。这个 flag 早在 API 17 就被标记 deprecated，
     *   但系统仍在实现，是目前唯一不需要 adb/root 就能从后台保住屏幕的手段。
     *   代价：后台投屏期间手机屏幕一直是暗亮的（scrcpy 能熄屏是因为它有 shell 权限）。
     * - `cpuLock`（PARTIAL_WAKE_LOCK）：兜住 CPU，避免 Doze 把编码和网络线程挂起。
     * - `wifiLock`（FULL_LOW_LATENCY / FULL_HIGH_PERF）：**关掉 Wi-Fi 省电**。
     *
     * 第三把为什么必须有：投屏是单向上行，手机往下几乎没流量，安卓会把无线
     * 周期性放进省电状态。实测（Mac 到手机同网段 ping）会出现 700–1400ms 的
     * 延迟尖峰和成片的丢包，而且**一个字节都没丢**——数据只是被缓冲到下一个唤醒窗口。
     * CPU 锁管不到无线，屏幕锁也管不到，只有 WifiLock 能让驱动保持全功率。
     */
    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        if (wakeLock == null) {
            runCatching {
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "lan-mirror:screen"
                )
                wl.setReferenceCounted(false)
                wl.acquire()
                wakeLock = wl
            }.onFailure {
                EventLog.log(this, "屏幕锁申请失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }
        if (cpuLock == null) {
            runCatching {
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lan-mirror:cpu")
                wl.setReferenceCounted(false)
                // 给个上限：万一用户忘了点停止，6 小时后自己释放，不至于整夜耗电
                wl.acquire(6 * 60 * 60 * 1000L)
                cpuLock = wl
            }
        }
        if (wifiLock == null) {
            runCatching {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                // LOW_LATENCY（API 29+）比老的 HIGH_PERF 更彻底：它还会要求 AP 侧
                // 给这条链路低延迟调度。29 以下退回 HIGH_PERF，同一件事的老接口。
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val wl = wm.createWifiLock(mode, "lan-mirror:wifi")
                wl.setReferenceCounted(false)
                wl.acquire()
                wifiLock = wl
            }.onFailure {
                EventLog.log(this, "Wi-Fi 高性能锁申请失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }
        EventLog.log(
            this,
            "唤醒锁：屏幕=${wakeLock?.isHeld == true} CPU=${cpuLock?.isHeld == true} " +
                    "Wi-Fi=${wifiLock?.isHeld == true}"
        )
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        runCatching { cpuLock?.release() }
        cpuLock = null
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    // ---------------------------------------------------------------- 控制

    private fun handleControl(bytes: ByteArray) {
        val c = Protocol.parseControl(bytes) ?: return
        val svc = RemoteInputService.instance

        when (c.type) {
            Protocol.TYPE_MOVE -> injector.onMove(nx(c.x), ny(c.y))

            Protocol.TYPE_DOWN -> {
                if (c.a == 2) {
                    // 右键 = 返回
                    svc?.global(AccessibilityService.GLOBAL_ACTION_BACK)
                    return
                }
                injector.onDown(nx(c.x), ny(c.y))
            }

            Protocol.TYPE_UP -> {
                if (c.a == 2) return
                injector.onUp(nx(c.x), ny(c.y))
            }

            Protocol.TYPE_SCROLL -> {
                if (c.a == 0) return
                val cx = nx(c.x)
                val cy = ny(c.y)
                // 桌面端把 70ms 内的滚动合并成一条，格数放在 a 里（±1..±5）。
                // 一格 = 屏幕高度的 18%，距离按格数放大；时长压到 120ms，
                // 连续滚的时候才不会一串 swipe 排队——那正是滚动「拖泥带水」的来源。
                val notches = kotlin.math.abs(c.a).coerceIn(1, 5)
                val span = physH * 0.18f * notches
                if (c.a > 0) {
                    // 向上滚 = 手指下滑
                    svc?.swipe(cx, cy - span / 2, cx, cy + span / 2, 120L)
                } else {
                    svc?.swipe(cx, cy + span / 2, cx, cy - span / 2, 120L)
                }
            }

            Protocol.TYPE_BACK -> svc?.global(AccessibilityService.GLOBAL_ACTION_BACK)
            Protocol.TYPE_HOME -> svc?.global(AccessibilityService.GLOBAL_ACTION_HOME)
            Protocol.TYPE_RECENTS -> svc?.global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            // 桌面端发现画面解不出来（丢了参考帧）时主动来要一帧关键帧
            Protocol.TYPE_IDR -> encoder?.requestKeyFrame()
            else -> { }
        }
    }

    /** 归一化 0..65535 -> 物理像素（触摸坐标系是物理屏幕，不是编码尺寸） */
    private fun nx(v: Int): Float = v.toFloat() / 65535f * physW
    private fun ny(v: Int): Float = v.toFloat() / 65535f * physH

    private fun infoJson(): String {
        val device = "${
            Build.MANUFACTURER.replace("\"", "")
        } ${Build.MODEL.replace("\"", "")}"
        return "{\"device\":\"$device\",\"width\":$encW,\"height\":$encH," +
                "\"physWidth\":$physW,\"physHeight\":$physH," +
                "\"projection\":$projectionAlive,\"version\":1}"
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        EventLog.log(this, "从最近任务里划掉（stopWithTask=false，服务继续运行）")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val reason = if (userStopped) "用户点停止" else "系统请求销毁服务（可能是 ROM 清理）"
        EventLog.log(this, "onDestroy：$reason")
        EventLog.markCleanExit(this, reason)

        running = false
        projectionAlive = false
        videoListening = false
        wsListening = false

        handler.removeCallbacks(watchdog)
        unregisterNetworkWatcher()
        unregisterScreenWatcher()
        releaseWakeLock()
        rawServer?.stop()
        wsServer?.stop()
        capturer?.release()
        encoder?.stop()
        broadcaster.closeAll()
        rawServer = null
        wsServer = null
        capturer = null
        encoder = null
        injector.reset()
        super.onDestroy()
    }
}
