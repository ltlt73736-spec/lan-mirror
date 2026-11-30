package com.sleepeveryday.lanmirror

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sleepeveryday.lanmirror.net.Protocol
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 刻意不用 appcompat / 任何 androidx 依赖：整个 APK 只依赖 Android SDK 本身，
 * 构建时不需要拉几百兆的依赖，编译快、包体小。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 0x1001
        private const val REQ_NOTIF = 0x1002
    }

    private lateinit var statusView: TextView
    private lateinit var addressView: TextView
    private lateinit var crashView: TextView
    private lateinit var clearCrashBtn: Button

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 屏幕一黑，VirtualDisplay 就没有新帧可采，编码器跟着停摆。
        // 这条只在 App 位于前台时生效，够覆盖「刚点开始投屏」这段调试期。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        requestNotificationPermission()
        showLastCrash()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 前台每 2 秒刷一次：端口状态和心跳要能实时看到，
        // 否则「切后台再回来」这类问题只能靠猜
        statusView.postDelayed(ticker, 2000)
    }

    override fun onPause() {
        statusView.removeCallbacks(ticker)
        super.onPause()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            statusView.postDelayed(this, 2000)
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#0F1115"))
        }

        root.addView(text("lan-mirror", 24f, "#E8EAED", bold = true))
        root.addView(text("局域网投屏 · 无需 adb", 13f, "#8A9099").also {
            it.setPadding(0, dp(4), 0, dp(20))
        })

        addressView = text("", 15f, "#7BD88F").also {
            it.typeface = android.graphics.Typeface.MONOSPACE
            it.setPadding(0, 0, 0, dp(16))
        }
        root.addView(addressView)

        statusView = text("", 13f, "#B8BEC7").also {
            it.setPadding(0, 0, 0, dp(24))
            it.setLineSpacing(0f, 1.3f)
        }
        root.addView(statusView)

        // 上次异常直接摆在这里：本机没有 adb，拿不到 logcat，屏幕就是唯一通道。
        crashView = text("", 11f, "#FF8A8A").also {
            it.typeface = android.graphics.Typeface.MONOSPACE
            it.setTextIsSelectable(true)
            it.setBackgroundColor(Color.parseColor("#2A1B1B"))
            it.setPadding(dp(12), dp(12), dp(12), dp(12))
            it.setLineSpacing(0f, 1.15f)
            it.visibility = View.GONE
        }
        root.addView(crashView)

        clearCrashBtn = button("清除错误信息", "#3A2B2B") {
            CrashLog.clear(this)
            crashView.visibility = View.GONE
            clearCrashBtn.visibility = View.GONE
        }.also { it.visibility = View.GONE }
        root.addView(clearCrashBtn)

        root.addView(button("开始投屏", "#2E7D5B") { requestCapture() })
        root.addView(button("打开无障碍设置（用于控制）", "#3A4A63") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("① 电池白名单（系统弹窗）", "#3A4A63") { requestBatteryExempt() })
        root.addView(button("② 应用启动管理（华为/荣耀必设）", "#3A4A63") { openStartupManager() })
        root.addView(button("停止", "#4A2B2B") {
            startService(Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_STOP
            })
            refresh()
        })
        root.addView(button("事件日志（掉线排查用）", "#33363D") { showEvents() })

        root.addView(text(
            "电脑端：lan-mirror-desktop <上面显示的 IP>\n" +
                "后台运行期间屏幕会保持暗亮——没有 adb 权限就做不到熄屏投屏。\n" +
                "华为/荣耀还差两步：①应用启动管理里设为「手动管理」，三个开关全允许；\n" +
                "②最近任务里把本应用卡片下拉锁定。否则系统照样会清后台。",
            12f, "#6B7280"
        ).also { it.setPadding(0, dp(28), 0, 0) })

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F1115"))
            addView(root)
        }
    }

    private fun text(s: String, sizeSp: Float, color: String, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(Color.parseColor(color))
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }

    private fun button(label: String, bg: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(bg))
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(10)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun requestCapture() {
        // 服务在跑但投影被系统收回了（切后台、锁屏都很常见），要允许重新授权。
        // 重新授权只会重建采集链路，端口和桌面端连接都不受影响。
        if (MirrorService.running && MirrorService.projectionAlive) {
            refresh()
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Activity 原生 API，避免引入 androidx")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            statusView.text = "已取消录屏授权"
            return
        }

        val intent = Intent(this, MirrorService::class.java).apply {
            action = MirrorService.ACTION_START
            putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
            putExtra(MirrorService.EXTRA_RESULT_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        // 服务里要建编码器和 VirtualDisplay，第一次刷新看是否还活着，
        // 第二次刷新把失败原因（如果有）带出来。
        statusView.postDelayed({ refresh() }, 600)
        statusView.postDelayed({ refresh() }, 2500)
    }

    /** 把上次落盘的异常贴到首页，最多 20 行——够看清异常类型和前三层调用栈。 */
    private fun showLastCrash() {
        val record = CrashLog.read(this) ?: return
        crashView.text = record.lineSequence().take(20).joinToString("\n")
        crashView.visibility = View.VISIBLE
        clearCrashBtn.visibility = View.VISIBLE
    }

    private fun refresh() {
        val ip = localIpv4()
        addressView.text = if (ip != null) "$ip:${Protocol.WS_PORT}" else "未连上 WiFi"

        val running = MirrorService.running
        val projection = MirrorService.projectionAlive
        val videoPort = MirrorService.videoListening
        val wsPort = MirrorService.wsListening
        val accessibility = isAccessibilityEnabled()

        val sb = StringBuilder()
        // 「被系统杀掉」必须摆在最上面：它和崩溃、和网络断开是三种完全不同的原因，
        // 但用户看到的都是「掉线」。不写清楚，就会一直去查错的代码。
        val killedAt = EventLog.abnormalAt(this)
        if (killedAt > 0) {
            sb.append("⚠ 上次是被系统杀掉的（最后活着 ").append(clock(killedAt))
                .append("），不是崩溃\n")
            sb.append("   → 点下方「② 应用启动管理」，关掉「自动管理」，三个开关全开\n")
        }
        sb.append(if (running) "投屏：运行中\n" else "投屏：未启动\n")

        if (running) {
            sb.append(
                if (projection) "画面：正常编码中\n"
                else "画面：投影已断，点「开始投屏」重新授权（端口不受影响）\n"
            )
            sb.append(
                "端口：${Protocol.VIDEO_PORT} ${if (videoPort) "监听中" else "未监听"} · " +
                    "${Protocol.WS_PORT} ${if (wsPort) "监听中" else "未监听"}\n"
            )
            val beat = EventLog.lastBeat(this)
            if (beat > 0) {
                val sec = ((System.currentTimeMillis() - beat) / 1000).coerceAtLeast(0)
                sb.append("后台心跳：${sec} 秒前\n")
            }
        } else {
            EventLog.lastEndReason(this)?.let {
                sb.append("上次结束：").append(it).append('\n')
            }
        }

        sb.append(if (accessibility) "控制：无障碍已开启\n" else "控制：无障碍未开启（只能看不能点）\n")
        sb.append(
            if (batteryExempt()) "后台：电池白名单已加入（启动管理要手动设为「手动管理」）"
            else "后台：未加白名单，进后台会被冻结、断网"
        )

        val err = MirrorService.lastError
        if (err != null) {
            sb.append("\n\n最近错误：").append(err)
        }

        statusView.text = sb.toString()
        statusView.setTextColor(
            Color.parseColor(
                when {
                    err != null -> "#FF6B6B"
                    killedAt > 0 -> "#FFB86B"
                    running && projection && videoPort && wsPort -> "#7BD88F"
                    running -> "#F0C36D"
                    else -> "#B8BEC7"
                }
            )
        )
    }

    private fun clock(ms: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

    /** 事件日志：跨进程保留，重启 App 也不丢，是掉线问题的唯一现场证据。 */
    private fun showEvents() {
        val content = EventLog.read(this).ifBlank { "（暂无记录）" }
        val tv = TextView(this).apply {
            text = content
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#C8CDD4"))
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#15181E"))
            addView(tv)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("事件日志")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("清空") { _, _ ->
                EventLog.clear(this)
                refresh()
            }
            .show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${com.sleepeveryday.lanmirror.input.RemoteInputService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun batteryExempt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * 第一步：申请系统级「忽略电池优化」。
     *
     * 以前这两步塞在一个按钮里：先弹电池弹窗，弹完就 return，用户永远走不到
     * 华为的「应用启动管理」——而决定进后台会不会被冻结的恰恰是后者。
     * 现在拆成两个按钮，各管一个开关，谁没设一眼看得出来。
     */
    private fun requestBatteryExempt() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || batteryExempt()) {
            statusView.text = "已在电池白名单里，接着点「② 应用启动管理」"
            return
        }
        val ok = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.isSuccess
        if (!ok) openStartupManager()
        statusView.postDelayed({ refresh() }, 800)
    }

    private fun openStartupManager() {
        val candidates = listOf(
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
            ),
            ComponentName(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            )
        )
        for (c in candidates) {
            val i = Intent().setComponent(c)
            if (packageManager.resolveActivity(i, 0) != null) {
                if (runCatching { startActivity(i) }.isSuccess) return
            }
        }
        // 兜底：应用详情页，至少能手动翻到「耗电管理 / 后台活动」
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    private fun localIpv4(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
