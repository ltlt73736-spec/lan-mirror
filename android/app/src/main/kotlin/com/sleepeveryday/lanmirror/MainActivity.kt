package com.sleepeveryday.lanmirror

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sleepeveryday.lanmirror.net.Protocol
import java.net.Inet4Address
import java.net.NetworkInterface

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
        setContentView(buildUi())
        requestNotificationPermission()
        showLastCrash()
    }

    override fun onResume() {
        super.onResume()
        refresh()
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
        root.addView(button("停止", "#4A2B2B") {
            startService(Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_STOP
            })
            refresh()
        })

        root.addView(text(
            "电脑端：浏览器打开 web/index.html，填上面的地址。\n" +
                "调试用：ffplay -fflags nobuffer -flags low_delay tcp://<IP>:" + Protocol.VIDEO_PORT,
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
        if (MirrorService.running) {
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
        // 服务里要建 VirtualDisplay，给它一点时间再刷新
        statusView.postDelayed({ refresh() }, 800)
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
        val accessibility = isAccessibilityEnabled()

        val sb = StringBuilder()
        sb.append(if (running) "投屏：运行中\n" else "投屏：未启动\n")
        sb.append(if (accessibility) "控制：无障碍已开启" else "控制：无障碍未开启（只能看不能点）")
        statusView.text = sb.toString()
        statusView.setTextColor(Color.parseColor(if (running) "#7BD88F" else "#B8BEC7"))
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${com.sleepeveryday.lanmirror.input.RemoteInputService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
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
