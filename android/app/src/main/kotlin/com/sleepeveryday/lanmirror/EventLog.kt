package com.sleepeveryday.lanmirror

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 落盘的事件日志，重启进程也不丢。
 *
 * 存在的理由：这台机器没有可用的 adb（USB 认不到手机），logcat 拿不到；
 * 而「切后台后端口消失」这种现象光看外面猜不出来——可能是服务被杀、
 * 可能是 accept 线程异常退出、也可能是端口绑定失败。
 * 把关键节点按时间写进 files/events.log，首页直接翻出来看，一次就能定性。
 *
 * 另外它还负责记录「上次进程是否正常收尾」：
 * 如果进程是被系统直接干掉的，就不会有 onDestroy 的收尾记录，下次开机一眼可见。
 */
object EventLog {

    private const val FILE = "events.log"
    private const val PREFS = "lan-mirror-run"
    private const val MAX_BYTES = 96 * 1024

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val hms = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lock = Any()

    fun log(ctx: Context, msg: String) {
        val line = "${fmt.format(Date())}  $msg\n"
        synchronized(lock) {
            runCatching {
                val f = File(ctx.filesDir, FILE)
                // 超上限就砍掉前一半，避免长期运行把存储写满
                if (f.length() > MAX_BYTES) {
                    val tail = f.readText().takeLast(MAX_BYTES / 2)
                    f.writeText(tail)
                }
                f.appendText(line)
            }
        }
    }

    fun read(ctx: Context): String = runCatching {
        File(ctx.filesDir, FILE).readText()
    }.getOrDefault("")

    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
    }

    // ---- 进程生命周期打点 ----

    /** 进程启动时调用。上一次若不是正常收尾，这里会留下明确记录。 */
    fun markProcessStart(ctx: Context) {
        val p = prefs(ctx)
        val dirty = p.getBoolean("dirty", false)
        val endAt = p.getLong("end_at", 0L)
        // 心跳每 3 秒写一次，是判断「最后还活着是什么时候」最可靠的依据。
        // 以前只看 end_at（只有正常收尾才写），被杀的情况下永远是 0，
        // 日志里就只能显示「最后记录 未知」——这条信息其实很值钱：
        // 有了它就能算出「切后台多少秒之后被杀的」。
        val lastAlive = maxOf(endAt, p.getLong("hb", 0L))
        if (dirty) {
            val whenText = if (lastAlive > 0) hms.format(Date(lastAlive)) else "未知"
            log(
                ctx,
                "⚠ 上次进程未正常收尾（最后活着 $whenText）：" +
                    "没有 onDestroy 记录 = 被系统直接杀掉（ROM 清理后台，不是崩溃）"
            )
            // 留给首页显示：红字提示 + 指路「应用启动管理」，直到下次正常停止才清除。
            // 同时清掉上上次的结束原因，避免首页显示一条早就过期的「用户点停止」。
            p.edit()
                .putBoolean("abnormal", true)
                .putLong("abnormal_at", lastAlive)
                .putString("end_reason", null)
                .apply()
        }
        p.edit().putBoolean("dirty", true).apply()
        // 版本号必须进日志：改完代码重新装了一次、结果看到的还是旧行为，
        // 十次里有八次是因为装的是旧 APK。写在这里就一眼能对上。
        val ver = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "?"
        log(
            ctx,
            "进程启动 v$ver pid=${Process.myPid()} " +
                "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        )
    }

    /** 服务正常收尾（用户点停止、或我们主动 stopSelf）时调用。 */
    fun markCleanExit(ctx: Context, reason: String) {
        val p = prefs(ctx)
        val at = System.currentTimeMillis()
        p.edit()
            .putBoolean("dirty", false)
            .putBoolean("abnormal", false)
            .putLong("abnormal_at", 0L)
            .putString("end_reason", reason)
            .putLong("end_at", at)
            .putLong("hb", at)
            .apply()
        log(ctx, "正常收尾：$reason")
    }

    /**
     * 上次是不是被系统杀掉的；返回被杀的那一刻（没有记录返回 0）。
     *
     * 首页拿它决定要不要顶一条红字。EMUI 上「后台被清理」和「代码崩了」
     * 表现完全不一样，但对用户是同一个「掉线」，必须区分开说，
     * 否则永远会去查错的代码。
     */
    fun abnormalAt(ctx: Context): Long {
        val p = prefs(ctx)
        return if (p.getBoolean("abnormal", false)) p.getLong("abnormal_at", 0L) else 0L
    }

    /**
     * 服务连续跑够久就撤掉「上次被杀」的提示。
     * 不然把后台权限设好之后，首页会一直红着，看着像还在坏。
     * 真被杀的话下次启动会重新置上。
     */
    fun clearAbnormal(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean("abnormal", false)) return
        p.edit().putBoolean("abnormal", false).putLong("abnormal_at", 0L).apply()
    }

    /** 上一次结束的原因（跨进程保留，供首页显示）。 */
    fun lastEndReason(ctx: Context): String? =
        prefs(ctx).getString("end_reason", null)

    // ---- 心跳：判断后台期间进程到底是活着还是被杀了 ----

    /**
     * 看门狗每 3 秒调一次。除了记时间戳，还负责**发现心跳断了多久**。
     *
     * 这是判「后台掉线」根因最直接的证据：进程如果是被系统杀掉，会有下一条
     * 「进程启动」记录；如果是被系统**冻结**（华为/荣耀的自动管理最常见），
     * 进程还在、通知还在、端口号也还占着，但线程根本不被调度——只有在解冻后
     * 的第一个心跳里才看得出中间断了几十秒。没有这条记录，日志会安静得像没事。
     */
    fun beat(ctx: Context) {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val prev = p.getLong("hb", 0L)
        p.edit().putLong("hb", now).apply()
        if (prev > 0 && now - prev > GAP_MS) {
            log(ctx, "⚠ 心跳中断 ${(now - prev) / 1000} 秒（进程被冻结或整机休眠，刚恢复）")
        }
    }

    /** 心跳间隔 3 秒，超过这个值就肯定不是调度抖动而是被挂起了 */
    private const val GAP_MS = 10_000L

    fun lastBeat(ctx: Context): Long = prefs(ctx).getLong("hb", 0L)

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
