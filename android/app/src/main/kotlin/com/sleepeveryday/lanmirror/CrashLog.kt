package com.sleepeveryday.lanmirror

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把异常写到应用私有目录，下次打开 App 时直接显示在首页。
 *
 * 为什么需要它：这台机器 adb 连不上华为手机，拿不到 logcat，出问题时只能靠
 * 「手机屏幕上看得见堆栈」这一个通道。所以宁可多存一份，也不要让异常静默消失。
 */
object CrashLog {

    private const val TAG = "lan-mirror"
    private const val FILE_NAME = "last-error.txt"

    fun record(context: Context, t: Throwable, where: String) {
        Log.e(TAG, "$where 失败", t)
        runCatching {
            val text = buildString {
                append("时间: ")
                append(SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()))
                append('\n')
                append("位置: ").append(where).append('\n')
                append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                append(" / Android ").append(Build.VERSION.RELEASE)
                append(" (API ").append(Build.VERSION.SDK_INT).append(")\n\n")
                append(Log.getStackTraceString(t))
            }
            File(context.filesDir, FILE_NAME).writeText(text)
        }
    }

    fun read(context: Context): String? = runCatching {
        File(context.filesDir, FILE_NAME).takeIf { it.exists() }?.readText()
    }.getOrNull()

    fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
    }
}
