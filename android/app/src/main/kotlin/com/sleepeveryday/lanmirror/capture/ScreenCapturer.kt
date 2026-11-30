package com.sleepeveryday.lanmirror.capture

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager

/**
 * MediaProjection + VirtualDisplay。
 *
 * 两个必须注意的点：
 *  1. Android 14 (API 34) 起，必须先 registerCallback 再 createVirtualDisplay，
 *     否则直接抛 IllegalStateException。
 *  2. VirtualDisplay 的尺寸就是编码尺寸，MediaProjection 会自动缩放内容。
 *     所以这里传的是「缩放后的编码尺寸」，不是物理分辨率。
 */
class ScreenCapturer(private val context: Context) {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    var onStopped: (() -> Unit)? = null

    fun physicalSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * 单独拆出来，是因为顺序有讲究：Android 14 要求进程里先有一个
     * type=mediaProjection 的前台服务在跑，才允许调用 getMediaProjection()。
     * 所以调用方必须 startForeground() 之后再来这里，反了会抛 SecurityException。
     */
    fun obtainProjection(resultCode: Int, data: Intent): MediaProjection {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mgr.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection 授权失败，resultCode=$resultCode")

        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                release()
                onStopped?.invoke()
            }
        }, Handler(Looper.getMainLooper()))
        projection = p
        return p
    }

    fun start(surface: Surface, width: Int, height: Int) {
        val p = projection ?: throw IllegalStateException("先调用 obtainProjection 再 start")
        virtualDisplay = p.createVirtualDisplay(
            "lan-mirror",
            width,
            height,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )
        projection = p
    }

    fun release() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null
    }

    companion object {
        /**
         * 按长边缩放到 maxLongEdge，然后向下对齐到 8 的倍数。
         * 多数编码器要求宽高是 8 或 16 的倍数，不对齐会出现绿边或直接 configure 失败。
         * 同时避免原图直灌（1260x2720）超出编码器能力上限。
         */
        fun fitEncodingSize(w: Int, h: Int, maxLongEdge: Int = 1600): Pair<Int, Int> {
            val longEdge = maxOf(w, h)
            if (longEdge <= maxLongEdge) return align8(w) to align8(h)
            val scale = maxLongEdge.toFloat() / longEdge
            return align8((w * scale).toInt()) to align8((h * scale).toInt())
        }

        private fun align8(v: Int): Int {
            val a = v and 0xFFFFFFF8.toInt()
            return if (a < 16) 16 else a
        }
    }
}
