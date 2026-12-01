package com.sleepeveryday.lanmirror.input

/**
 * 鼠标的 DOWN / MOVE / UP → 手机上的连续触摸。
 *
 * 老实现是「攒到 UP 才提交一个完整手势」：拖动、滚动全程没有任何反馈，
 * 松手才「啪」地跳一下 —— 这就是操作延迟的主要来源。现在按下即落指、
 * 移动即续笔（见 RemoteInputService 的 begin/moveTo/end），松手才抬指。
 *
 * 点击 / 长按 / 滑动不再由这里判断：手指是真的按在屏幕上，
 * 交给系统按它自己的触摸判定去识别，长按菜单也会在按住时就出现。
 */
class GestureInjector {

    private var down = false

    fun onDown(x: Float, y: Float) {
        down = true
        RemoteInputService.instance?.begin(x, y)
    }

    fun onMove(x: Float, y: Float) {
        if (!down) return
        RemoteInputService.instance?.moveTo(x, y)
    }

    fun onUp(x: Float, y: Float) {
        if (!down) return
        down = false
        RemoteInputService.instance?.end(x, y)
    }

    /** 控制连接断了 / 服务要停：把还没抬起来的那根手指收掉 */
    fun reset() {
        if (!down) return
        down = false
        RemoteInputService.instance?.cancel()
    }
}
