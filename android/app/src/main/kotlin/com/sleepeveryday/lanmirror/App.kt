package com.sleepeveryday.lanmirror

import android.app.Application
import kotlin.system.exitProcess

/**
 * 兜住所有没人 catch 的异常：先落盘，再交回系统原来的处理器。
 *
 * 注意这里不能吞掉异常。交给默认处理器，系统才会正常弹出「应用已停止」并把进程杀掉；
 * 否则应用会卡在一个半死的状态，比闪退更难判断。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()

        // 进程启动第一条记录。上一次如果是被系统直接杀掉的，
        // 这里会补一条「上次未正常收尾」，是判断「服务被杀 vs 端口掉了」的关键依据。
        EventLog.markProcessStart(this)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CrashLog.record(this, error, "未捕获异常 @ ${thread.name}")
            EventLog.log(this, "未捕获异常 @ ${thread.name}：${error.javaClass.simpleName}: ${error.message}")
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                exitProcess(10)
            }
        }
    }
}
