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
        return START_STICKY
    }

    private fun startMirroring(resultCode: Int, data: Intent) {
        if (running) return

        // 第一件事必须是立起前台服务，两个硬约束都指向这里：
        //  1) Android 14 起，getMediaProjection() 要求进程里已经存在 type=mediaProjection
        //     的前台服务，否则抛 SecurityException；
        //  2) startForegroundService() 之后 5 秒内必须调用 startForeground()，
        //     否则系统抛 RemoteServiceException 直接杀进程（表现就是点按钮闪退）。
        // 之前的顺序是「先 obtainProjection 再 startForeground」，两条都踩了。
        startForegroundNow()

        val cap = ScreenCapturer(this)
        capturer = cap

        val (pw, ph) = cap.physicalSize()
        physW = pw
        physH = ph
        val (w, h) = ScreenCapturer.fitEncodingSize(pw, ph)
        encW = w
        encH = h
        Log.i(TAG, "屏幕 ${pw}x${ph} -> 编码 ${w}x${h}")

        val enc = H264Encoder(
            width = w,
            height = h,
            onFrame = { flag, bytes, off, len ->
                broadcaster.broadcast(flag, bytes, off, len)
            },
            onConfig = { cfg -> broadcaster.setConfig(cfg, w, h) }
        )
        enc.start()
        encoder = enc

        cap.obtainProjection(resultCode, data)

        cap.onStopped = {
            Log.i(TAG, "MediaProjection 被系统停止")
            stopSelf()
        }
        cap.start(enc.inputSurface, w, h)

        rawServer = RawVideoServer(Protocol.VIDEO_PORT, broadcaster).also { it.start() }
        wsServer = WebSocketServer(
            port = Protocol.WS_PORT,
            broadcaster = broadcaster,
            onControl = ::handleControl,
            infoProvider = ::infoJson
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
