package com.hellcat.wxfriendcheck

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvPerm: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvLog: TextView
    private lateinit var svLog: androidx.core.widget.NestedScrollView
    private lateinit var btnPerm: Button
    private lateinit var btnStart: Button
    private lateinit var btnTag: Button
    private lateinit var btnClear: Button
    private lateinit var etLimit: EditText
    private lateinit var etDelay: EditText

    private lateinit var tvNormal: TextView
    private lateinit var tvDeleted: TextView
    private lateinit var tvBlocked: TextView
    private lateinit var tvAbnormal: TextView
    private lateinit var tvUnknown: TextView
    private lateinit var tvSkipped: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var advancedPanel: LinearLayout
    private lateinit var tvArrow: TextView

    private var scanner: Scanner? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvPerm = findViewById(R.id.tvPerm)
        tvProgress = findViewById(R.id.tvProgress)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)
        btnPerm = findViewById(R.id.btnPerm)
        btnStart = findViewById(R.id.btnStart)
        btnTag = findViewById(R.id.btnTag)
        btnClear = findViewById(R.id.btnClear)
        etLimit = findViewById(R.id.etLimit)
        etDelay = findViewById(R.id.etDelay)
        tvNormal = findViewById(R.id.tvNormal)
        tvDeleted = findViewById(R.id.tvDeleted)
        tvBlocked = findViewById(R.id.tvBlocked)
        tvAbnormal = findViewById(R.id.tvAbnormal)
        tvUnknown = findViewById(R.id.tvUnknown)
        tvSkipped = findViewById(R.id.tvSkipped)
        pbProgress = findViewById(R.id.pbProgress)
        advancedPanel = findViewById(R.id.advancedPanel)
        tvArrow = findViewById(R.id.tvArrow)

        if (!Store.load(this)) {
            Toast.makeText(
                this,
                "上次结果文件损坏，已备份为 results.json.bad",
                Toast.LENGTH_LONG
            ).show()
        }

        btnPerm.setOnClickListener { openAccessibilitySettings() }

        btnStart.setOnClickListener {
            if (Running.service == null) {
                Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (Running.running) {
                Toast.makeText(this, "正在运行中", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            confirmStart()
        }

        btnClear.setOnClickListener { confirmClear() }

        findViewById<Button>(R.id.btnResults).setOnClickListener {
            startActivity(Intent(this, ResultsActivity::class.java))
        }

        findViewById<Button>(R.id.btnExport).setOnClickListener { showExportDialog() }

        btnTag.setOnClickListener { startTagging() }

        findViewById<LinearLayout>(R.id.advancedHeader).setOnClickListener {
            val open = advancedPanel.visibility == View.VISIBLE
            advancedPanel.visibility = if (open) View.GONE else View.VISIBLE
            tvArrow.text = if (open) "›" else "⌄"
        }

        Running.listener = { runOnUiThread { refreshUi() } }
        Logx.listener = { runOnUiThread { appendLog(it) } }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        // 界面日志只保留最近 300 行，避免 TextView 越跑越大
        logLines.clear()
        Logx.dump().lines().takeLast(300).forEach { logLines.addLast(it) }
        tvLog.text = logLines.joinToString("\n")
        scrollLogToBottom()
        // tvLog 可选中会抢焦点，把外层页面拉下去；布局完成后再钉回顶部
        val root = findViewById<androidx.core.widget.NestedScrollView>(R.id.rootScroll)
        root.postDelayed({ root.scrollTo(0, 0) }, 200)
    }

    private fun refreshUi() {
        val on = Running.service != null
        tvPerm.text = if (on) "无障碍服务：已开启 ✓" else "无障碍服务：未开启"
        tvPerm.setTextColor(if (on) 0xFF1AAD19.toInt() else 0xFFD93025.toInt())
        btnPerm.text = if (on) "无障碍已开启" else "去开启无障碍权限"

        tvProgress.text = when {
            Running.running && Running.paused -> "已暂停（在悬浮条上点「继续」恢复）"
            Running.running -> "检测中 · ${Running.currentTarget}"
            Store.total() > 0 -> "上次结果：共 ${Store.total()} 位"
            else -> "未开始"
        }
        pbProgress.isIndeterminate = Running.running

        tvNormal.text = Store.countBy(FriendStatus.NORMAL).toString()
        tvDeleted.text = Store.countBy(FriendStatus.DELETED).toString()
        tvBlocked.text = Store.countBy(FriendStatus.BLOCKED).toString()
        tvAbnormal.text = Store.countBy(FriendStatus.ACCOUNT_ABNORMAL).toString()
        tvUnknown.text = Store.countBy(FriendStatus.UNKNOWN).toString()
        tvSkipped.text = Store.countBy(FriendStatus.SKIPPED).toString()

        // 检测和打标签互斥：任一在跑，另一个入口也禁用
        val idle = !Running.running && !Running.busy
        btnStart.isEnabled = idle
        btnTag.isEnabled = idle
        btnClear.isEnabled = idle
    }

    private val logLines = ArrayDeque<String>()

    private fun appendLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > 300) logLines.removeFirst()
        tvLog.text = logLines.joinToString("\n")
        scrollLogToBottom()
    }

    override fun onDestroy() {
        Running.listener = null
        Logx.listener = null
        super.onDestroy()
    }

    /** 日志自动滚到最新一行（仍可手动往上翻）。 */
    private fun scrollLogToBottom() {
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "找到「微信单向好友检测」并打开", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "打不开设置：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmStart() {
        val limit = etLimit.text.toString().trim().toIntOrNull() ?: 0
        val delay = etDelay.text.toString().trim().toLongOrNull() ?: 300L

        if (delay < 300) {
            Toast.makeText(this, "间隔太短容易点错人，请设 300 以上", Toast.LENGTH_LONG).show()
            return
        }
        if (delay > 60_000) {
            Toast.makeText(this, "间隔太大，最多 60000ms", Toast.LENGTH_LONG).show()
            return
        }
        if (Running.busy) {
            Toast.makeText(this, "正在打标签，等它结束再检测", Toast.LENGTH_SHORT).show()
            return
        }

        val chargeText = "⚠ 长时间检测请插充电器，屏幕会保持常亮（别锁屏、别打断）"
        val msgText = """
            即将开始自动检测。

            • 会逐个打开好友的转账页并输入 0.01 元
            • 不会真实转账，不会要求支付密码
            • 对方不会收到任何提示
            $chargeText

            本次：${if (limit == 0) "全部好友" else "$limit 位"}
            单步间隔：${delay}ms

            预计每个好友 5~15 秒。
            """.trimIndent()
        val msg = android.text.SpannableString(msgText)
        val chargeStart = msgText.indexOf(chargeText)
        if (chargeStart >= 0) {
            msg.setSpan(
                android.text.style.ForegroundColorSpan(0xFFD93025.toInt()),
                chargeStart, chargeStart + chargeText.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            msg.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                chargeStart, chargeStart + chargeText.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        AlertDialog.Builder(this)
            .setTitle("确认开始检测")
            .setMessage(msg)
            .setPositiveButton("开始") { _, _ ->
                Running.reset()
                Running.limit = limit
                Running.stepDelayMs = delay
                // ★ 不再无脑清空：保留已有结果，扫描时自动跳过已检测的好友（断点续跑）。
                //   要彻底重来，请在系统设置里清除本应用的数据。
                if (Store.total() == 0) Store.begin()
                scanner = Scanner(this).also { it.start() }
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportDialog() {
        if (Store.total() == 0) {
            Toast.makeText(this, "还没有结果", Toast.LENGTH_SHORT).show()
            return
        }
        val abnormal = Store.all().count { it.status.isAbnormal }
        val dp = resources.displayMetrics.density
        // ★ AlertDialog 的 message 和 items 同开会互相顶掉（实测只剩文字），
        //   这里用自定义提示文字 + 三个按钮，保证说明和两个导出入口都在。
        val hint = TextView(this).apply {
            text = "完整 CSV：全部 ${Store.total()} 条检测结果，含状态、微信号和检测时间。\n" +
                "异常名单：只列出已被删除 / 已拉黑的好友（当前 $abnormal 位），可直接查看或分享。"
            textSize = 14f
            setTextColor(0xFF666666.toInt())
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
        }
        val warn = TextView(this).apply {
            text = "⚠ 导出内容未脱敏，包含好友昵称和微信号，请妥善保管。"
            textSize = 14f
            setTextColor(0xFFD93025.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding((24 * dp).toInt(), (10 * dp).toInt(), (24 * dp).toInt(), 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(warn)
        }
        AlertDialog.Builder(this)
            .setTitle("导出")
            .setView(box)
            .setPositiveButton("完整 CSV") { _, _ -> share(Store.exportCsv(this)) }
            .setNegativeButton("异常名单") { _, _ -> showAbnormal(Store.exportAbnormal(this)) }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun confirmClear() {
        if (Running.running || Running.busy) {
            Toast.makeText(this, "任务运行中，先停止再清空", Toast.LENGTH_SHORT).show()
            return
        }
        if (Store.total() == 0) {
            Toast.makeText(this, "没有结果可清空", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空全部结果")
            .setMessage("将删除本机保存的全部 ${Store.total()} 条检测结果，且不可恢复。确定吗？")
            .setPositiveButton("清空") { _, _ ->
                Store.clear()
                Store.save(this)
                refreshUi()
                Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startTagging() {
        if (Running.service == null) {
            Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (Running.running || Running.busy) {
            Toast.makeText(this, "已有任务在跑，先等它结束", Toast.LENGTH_SHORT).show()
            return
        }
        val abnormal = Store.all().count { it.status.isAbnormal }
        if (abnormal == 0) {
            Toast.makeText(this, "没有异常好友可打标签", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("给异常好友打标签")
            .setMessage(
                """
                将给 $abnormal 位「已被删除 / 已拉黑」的好友打上标签。

                • 已删除 → @被删除
                • 已拉黑 → @被拉黑
                • 没有自定义微信号的会按昵称搜索，并核对资料页微信号
                • 标签不存在会自动新建
                • 过程中不要动手机

                确定开始？
                """.trimIndent()
            )
            .setPositiveButton("开始") { _, _ -> Tagger(applicationContext).start() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun share(f: File) {
        try {
            val uri: Uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f
            )
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "导出 CSV"))
        } catch (t: Throwable) {
            Toast.makeText(this, "导出失败：${t.message}\n文件在 ${f.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAbnormal(f: File) {
        AlertDialog.Builder(this)
            .setTitle("异常好友名单")
            .setMessage(f.readText())
            .setPositiveButton("分享") { _, _ -> share(f) }
            .setNegativeButton("关闭", null)
            .show()
    }
}
