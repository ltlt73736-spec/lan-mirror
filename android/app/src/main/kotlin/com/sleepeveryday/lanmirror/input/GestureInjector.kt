package com.sleepeveryday.lanmirror.input

import android.os.SystemClock
import kotlin.math.hypot

/**
 * 把鼠标的 DOWN / MOVE / UP 三个独立事件，合成一个完整的手势再提交。
 *
 * 为什么不能 DOWN 时就注入：dispatchGesture 不是「按下」，是整个手势一次性提交。
 * 如果 DOWN 就发一个 tap，UP 再发一个 swipe，屏幕上会出现两次触摸。
 *
 * 所以这里攒着：DOWN 记起点和时间，MOVE 只更新最后的点（不注入），UP 时根据
 * 「有没有移动」+「按了多久」决定发 tap / 长按 / swipe。
 */
class GestureInjector {

    private var down = false
    private var startX = 0f
    private var startY = 0f
    private var downAt = 0L
    private var moved = false

    /** 小于这个像素距离都算点击，避免手抖变成微小滑动 */
    private val moveThreshold = 12f

    fun onDown(x: Float, y: Float) {
        down = true
        moved = false
        startX = x
        startY = y
        downAt = SystemClock.uptimeMillis()
    }

    fun onMove(x: Float, y: Float) {
        if (!down) return
        if (!moved) {
            val d = hypot((x - startX).toDouble(), (y - startY).toDouble())
            if (d > moveThreshold) moved = true
        }
    }

    fun onUp(x: Float, y: Float) {
        if (!down) return
        down = false

        val service = RemoteInputService.instance ?: return
        val held = SystemClock.uptimeMillis() - downAt

        when {
            !moved && held < 220L -> service.tap(startX, startY, 60L)
            !moved -> service.tap(startX, startY, held.coerceAtMost(1800L))
            else -> service.swipe(startX, startY, x, y, held.coerceIn(60L, 300L))
        }
    }

    fun reset() {
        down = false
        moved = false
    }
}
