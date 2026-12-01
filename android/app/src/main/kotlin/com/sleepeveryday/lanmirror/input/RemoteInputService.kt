package com.sleepeveryday.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * 注入的唯一合法通道。
 *
 * 对比 scrcpy：它用 InputManager.injectInputEvent，那个 API 要 INJECT_EVENTS 权限
 * （signature|privileged|shell），App 永远拿不到。无障碍的 dispatchGesture 是普通 App
 * 能做到的上限。
 *
 * 「一次只能提交一个完整手势、按下和抬起不能分离」这个限制可以绕过：
 * StrokeDescription 支持 willContinue + continueStroke —— 一笔没走完就先把下一段接上，
 * 手指就不会抬起来。于是 DOWN / MOVE / UP 可以真的分开走：
 *
 *   begin()  → 落指，先给 SEG_MS 一段，标记「还会续」
 *   moveTo() → 从上一个落点连到新点，一段 8~40ms，跟着鼠标走
 *   end()    → 最后一段把 willContinue 置 false，笔走完就是真正的抬手
 *
 * 手指停住不动时由 holdTick 每 40ms 续一小段：没有任何 MOVE 也要续，
 * 否则这一段到期系统就会抬手，长按和「拖到一半停一下」全都会断。
 *
 * 所有方法都 post 到主线程，状态只有一份，免得控制线程和主线程抢。
 */
class RemoteInputService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteInputService? = null
            private set

        /** 每段笔画的时长：越短越跟手，代价是每秒多次 dispatchGesture */
        private const val SEG_MS = 24L

        /** 手指停住时用来续命的那一段 */
        private const val HOLD_MS = 160L

        /** 抬手指的最后一段 */
        private const val UP_MS = 8L
    }

    private val main = Handler(Looper.getMainLooper())

    // 下面这些只在主线程读写
    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f
    private var lastAt = 0L

    private val holdTick = object : Runnable {
        override fun run() {
            val s = stroke ?: return
            val now = SystemClock.uptimeMillis()
            if (now - lastAt >= 40) {
                val next = runCatching {
                    s.continueStroke(pointPath(), 0, HOLD_MS, true)
                }.getOrNull()
                if (next != null) {
                    stroke = next
                    lastAt = now
                    dispatchStroke(next)
                }
            }
            main.postDelayed(this, 40)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 本服务只做注入，不需要监听窗口内容
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        main.post { cancelNow() }
        main.removeCallbacks(holdTick)
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ 连续手势

    /** 落指。后续 moveTo / end 都接着这一笔。 */
    fun begin(x: Float, y: Float) {
        main.post {
            // 上一笔要是没收干净，先收掉，免得出现两根手指
            cancelNow()
            lastX = x
            lastY = y
            lastAt = SystemClock.uptimeMillis()
            val s = GestureDescription.StrokeDescription(pointPath(), 0, SEG_MS, true)
            stroke = s
            dispatchStroke(s)
            main.removeCallbacks(holdTick)
            main.postDelayed(holdTick, SEG_MS)
        }
    }

    /** 跟手：从上一个落点连到新点。 */
    fun moveTo(x: Float, y: Float) {
        main.post {
            val s = stroke ?: return@post
            if (x == lastX && y == lastY) return@post
            val now = SystemClock.uptimeMillis()
            val dur = (now - lastAt).coerceIn(8L, 40L)
            val next = runCatching {
                s.continueStroke(linePath(x, y), 0, dur, true)
            }.getOrNull() ?: return@post
            stroke = next
            lastX = x
            lastY = y
            lastAt = now
            dispatchStroke(next)
        }
    }

    /** 抬指：最后一段 willContinue=false，走完系统就把指针抬起来。 */
    fun end(x: Float, y: Float) {
        main.post {
            val s = stroke ?: return@post
            stroke = null
            main.removeCallbacks(holdTick)
            val next = runCatching {
                s.continueStroke(linePath(x, y), 0, UP_MS, false)
            }.getOrNull() ?: return@post
            lastX = x
            lastY = y
            dispatchStroke(next)
        }
    }

    /** 连接断了 / 服务要停：绝不能让手指留在屏幕上。 */
    fun cancel() {
        main.post { cancelNow() }
    }

    private fun cancelNow() {
        val s = stroke ?: return
        stroke = null
        main.removeCallbacks(holdTick)
        // 原地收一笔，1ms 走完即抬指
        val next = runCatching {
            s.continueStroke(pointPath(), 0, 1, false)
        }.getOrNull() ?: return
        dispatchStroke(next)
    }

    // ------------------------------------------------------------ 一次性手势

    /** 单击：路径只有一个点，靠 duration 区分点按和长按 */
    fun tap(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        dispatchOne(path, durationMs)
    }

    /** 滑动：滚轮用。至少两个点，duration 太大系统会当成长按拖动 */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        dispatchOne(path, durationMs)
    }

    fun global(action: Int): Boolean = performGlobalAction(action)

    private fun dispatchOne(path: Path, durationMs: Long) {
        val stroke = GestureDescription.StrokeDescription(
            path, 0, durationMs.coerceIn(1L, 2000L)
        )
        dispatchStroke(stroke)
    }

    private fun dispatchStroke(s: GestureDescription.StrokeDescription) {
        val gesture = GestureDescription.Builder().addStroke(s).build()
        // 第三个参数传 null 表示不关心回调；dispatchGesture 本身不阻塞
        runCatching { dispatchGesture(gesture, null, null) }
    }

    /** 单点路径 = 不移动的触摸 */
    private fun pointPath(): Path = Path().apply { moveTo(lastX, lastY) }

    private fun linePath(x: Float, y: Float): Path = Path().apply {
        moveTo(lastX, lastY)
        lineTo(x, y)
    }
}
