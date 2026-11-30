package com.sleepeveryday.lanmirror

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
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
        private const val TAG = "lan-mirror"
        private const val CHANNEL_ID = "mirror"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.sleepeveryday.lanmirror.START"
        const val ACTION_STOP = "com.sleepeveryday.lanmirror.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        @Volatile
        var running = false
            private set

        /** 最近一次启动失败的原因，首页直接显示，不用 adb 也能看到。 */
        @Volatile
        var lastError: String? = null
            private set
    }

    private var encoder: H264Encoder? = null
    private var capturer: ScreenCapturer? = null
    private var rawServer: RawVideoServer? = null
    private var wsServer: WebSocketServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null

    private val broadcaster = FrameBroadcaster()
    private val injector = GestureInjector()

    private var encW = 0
    private var encH = 0
    private var physW = 0
    private var physH = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
                if (data != null) {
                    try {
                        startMirroring(code, data)
                    } catch (e: Throwable) {
                        // 抓到 Throwable 而不是 Exception：华为 ROM 上有些失败是
                        // NoSuchMethodError / ExceptionInInitializerError 这类 Error。
                        CrashLog.record(this, e, "启动投屏")
                        lastError = describe(e)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            ACTION_STOP -> stopSelf()
        }
        // 不能用 START_STICKY：服务被杀后系统用 null intent 把它拉起来，
        // 新实例既没有 projection token 又没调过 startForeground()，
        // 5 秒内会被系统判为「没进入前台」直接杀掉，日志里只看到反复重启
        return START_NOT_STICKY
    }

    private fun startMirroring(resultCode: Int, data: Intent) {
        if (running) return
        lastError = null

        // 第一件事必须是立起前台服务，两个硬约束都指向这里：
        //  1) Android 14 起，getMediaProjection() 要求进程里已经存在 type=mediaProjection
        //     的前台服务，否则抛 SecurityException；
        //  2) startForegroundService() 之后 5 秒内必须调用 startForeground()，
        //     否则系统抛 RemoteServiceException 直接杀进程（表现就是点按钮闪退）。
        // 之前的顺序是「先 obtainProjection 再 startForeground」，两条都踩了。
        startForegroundNow()
        // 华为在息屏/后台时会很快把服务回收，部分唤醒锁至少保住 CPU，
        // 让编码和网络线程不至于被 Doze 掐死
        acquireWakeLock()

        val cap = ScreenCapturer(this)
        capturer = cap

        val (pw, ph) = cap.physicalSize()
        physW = pw
        physH = ph
        val (w, h) = ScreenCapturer.fitEncodingSize(pw, ph)
        encW = w
        encH = h
        Log.i(TAG, "屏幕 ${pw}x${ph} -> 请求编码 ${w}x${h}")

        val enc = H264Encoder(
            targetWidth = w,
            targetHeight = h,
            onFrame = { flag, bytes, off, len ->
                broadcaster.broadcast(flag, bytes, off, len)
            },
            // 这里引用的是属性而不是构造参数：编码器可能降级到更小的尺寸，
            // 实际值要等 start() 成功之后才知道。
            onConfig = { cfg -> broadcaster.setConfig(cfg, encW, encH) }
        )
        enc.start()
        encoder = enc
        // 主动要一帧 IDR：编码器刚起来时可能先吐一串 P 帧，
        // 客户端这时候连上来会一帧都解不出
        enc.requestKeyFrame()

        // 用编码器实际接受的分辨率建 VirtualDisplay，不能再拿请求值——
        // 降级之后两者不一致，VirtualDisplay 会按错误尺寸缩放，画面会变形。
        encW = enc.width
        encH = enc.height
        Log.i(TAG, "编码器 ${enc.codecName} -> 实际 ${encW}x${encH}@${enc.fps}")

        cap.obtainProjection(resultCode, data)

        cap.onStopped = {
            // 系统收回投影的几条路：锁屏（Android 15 QPR1+ 强制）、用户点了状态栏的
            // 投屏芯片、被系统判定异常、或 ROM 在后台冻结时断开。App 内无法恢复，
            // 但必须留下原因——否则表现就是「后台放一会儿，什么都没说就断了」。
            Log.i(TAG, "MediaProjection 被系统停止")
            lastError = "投影被系统停止（锁屏或系统回收）。重新点「开始投屏」即可。"
            stopSelf()
        }
        cap.start(enc.inputSurface, encW, encH)

        // 客户端一接入就补 config + 要一个 IDR，否则后接进来的客户端
        // 手上全是 P 帧，会长时间黑屏（实测华为编码器 12 秒都不给一个 IDR）
        rawServer = RawVideoServer(Protocol.VIDEO_PORT, broadcaster) {
            encoder?.requestKeyFrame()
        }.also { it.start() }
        wsServer = WebSocketServer(
            port = Protocol.WS_PORT,
            broadcaster = broadcaster,
            onControl = ::handleControl,
            infoProvider = ::infoJson,
            onClient = { encoder?.requestKeyFrame() }
        ).also { it.start() }

        running = true
        Log.i(TAG, "服务已启动，端口 ${Protocol.VIDEO_PORT}(raw) / ${Protocol.WS_PORT}(ws)")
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

        val notif: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText("局域网端口 ${Protocol.WS_PORT}")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle(getString(R.string.notif_title))
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .build()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /** 压成一行给首页显示；完整堆栈由 CrashLog 落盘。 */
    private fun describe(e: Throwable): String {
        val msg = e.message?.replace('\n', ' ')?.take(200) ?: ""
        return "${e.javaClass.simpleName}: $msg"
    }

    /**
     * 两把锁，都是为了「App 进后台不断线」：
     *
     * - `wakeLock`（SCREEN_DIM_WAKE_LOCK）：让屏幕**不熄灭**。这是关键——
     *   Android 15 QPR1 起，设备锁屏会让系统直接停掉 MediaProjection；
     *   屏幕一黑，投屏就等于结束了。这个 flag 早在 API 17 就被标记 deprecated，
     *   但系统仍在实现，是目前唯一不需要 adb/root 就能从后台保住屏幕的手段。
     *   代价：后台投屏期间手机屏幕一直是暗亮的（scrcpy 能熄屏是因为它有 shell 权限）。
     * - `cpuLock`（PARTIAL_WAKE_LOCK）：兜住 CPU，避免 Doze 把编码和网络线程挂起。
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
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        runCatching { cpuLock?.release() }
        cpuLock = null
    }

    // ---- 控制事件 ----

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
                val cx = nx(c.x)
                val cy = ny(c.y)
                val span = physH * 0.22f
                if (c.a > 0) {
                    // 向上滚 = 手指下滑
                    svc?.swipe(cx, cy - span / 2, cx, cy + span / 2, 150L)
                } else {
                    svc?.swipe(cx, cy + span / 2, cx, cy - span / 2, 150L)
                }
            }

            Protocol.TYPE_BACK -> svc?.global(AccessibilityService.GLOBAL_ACTION_BACK)
            Protocol.TYPE_HOME -> svc?.global(AccessibilityService.GLOBAL_ACTION_HOME)
            Protocol.TYPE_RECENTS -> svc?.global(AccessibilityService.GLOBAL_ACTION_RECENTS)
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
                "\"physWidth\":$physW,\"physHeight\":$physH,\"version\":1}"
    }

    override fun onDestroy() {
        running = false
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
