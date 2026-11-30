package com.sleepeveryday.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

/**
 * 注入的唯一合法通道。
 *
 * 对比 scrcpy：它用 InputManager.injectInputEvent，那个 API 要 INJECT_EVENTS 权限
 * （signature|privileged|shell），App 永远拿不到。无障碍的 dispatchGesture 是普通 App
 * 能做到的上限，代价是 20~50ms 延迟，且一次只能提交一个完整手势（不能按下/抬起分离）。
 */
class RemoteInputService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteInputService? = null
            private set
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
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** 单击 / 长按：路径只有一个点，靠 duration 区分 */
    fun tap(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        dispatch(path, durationMs)
    }

    /** 滑动：至少两个点。duration 超过 300ms 会被系统当成拖拽，别给太大 */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        dispatch(path, durationMs)
    }

    fun global(action: Int): Boolean = performGlobalAction(action)

    private fun dispatch(path: Path, durationMs: Long) {
        val stroke = GestureDescription.StrokeDescription(
            path, 0, durationMs.coerceIn(1L, 2000L)
        )
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        // 第三个参数传 null 表示不关心回调；dispatchGesture 本身不阻塞
        dispatchGesture(gesture, null, null)
    }
}
