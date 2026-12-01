package com.hellcat.wxfriendcheck

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** 检测结果列表：按状态筛选，长按复制昵称/微信号。 */
class ResultsActivity : AppCompatActivity() {

    private lateinit var resultList: LinearLayout
    private val chips = mutableMapOf<FriendStatus?, TextView>()
    private var filter: FriendStatus? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_results)
        Store.load(this)

        resultList = findViewById(R.id.resultList)
        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }

        chips[FriendStatus.DELETED] = findViewById(R.id.chipDeleted)
        chips[null] = findViewById(R.id.chipAll)
        chips[FriendStatus.BLOCKED] = findViewById(R.id.chipBlocked)
        chips[FriendStatus.UNKNOWN] = findViewById(R.id.chipUnknown)
        chips[FriendStatus.SKIPPED] = findViewById(R.id.chipSkipped)
        chips[FriendStatus.FAILED] = findViewById(R.id.chipFailed)
        chips[FriendStatus.NORMAL] = findViewById(R.id.chipNormal)
        chips[FriendStatus.ACCOUNT_ABNORMAL] = findViewById(R.id.chipAbnormal)

        for ((status, chip) in chips) {
            chip.setOnClickListener { setFilter(status) }
        }
        updateChipLabels()

        val start = if (Store.countBy(FriendStatus.DELETED) > 0) FriendStatus.DELETED else null
        setFilter(start)
    }

    private fun updateChipLabels() {
        chips[FriendStatus.DELETED]?.text = "已删除 ${Store.countBy(FriendStatus.DELETED)}"
        chips[null]?.text = "全部 ${Store.total()}"
        chips[FriendStatus.BLOCKED]?.text = "已拉黑 ${Store.countBy(FriendStatus.BLOCKED)}"
        chips[FriendStatus.UNKNOWN]?.text = "无法判定 ${Store.countBy(FriendStatus.UNKNOWN)}"
        chips[FriendStatus.SKIPPED]?.text = "已跳过 ${Store.countBy(FriendStatus.SKIPPED)}"
        chips[FriendStatus.FAILED]?.text = "失败 ${Store.countBy(FriendStatus.FAILED)}"
        chips[FriendStatus.NORMAL]?.text = "正常 ${Store.countBy(FriendStatus.NORMAL)}"
        chips[FriendStatus.ACCOUNT_ABNORMAL]?.text =
            "账号异常 ${Store.countBy(FriendStatus.ACCOUNT_ABNORMAL)}"
    }

    private fun setFilter(f: FriendStatus?) {
        filter = f
        for ((status, chip) in chips) {
            val active = status == f
            chip.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            chip.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF555555.toInt())
        }
        render()
    }

    private fun render() {
        resultList.removeAllViews()
        val items = Store.all()
            .filter { filter == null || it.status == filter }
            .sortedWith(compareBy({ order(it.status) }, { it.name }))

        if (items.isEmpty()) {
            val tv = TextView(this).apply {
                text = "没有记录"
                setTextColor(0xFF9AA0A8.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(40, 80, 40, 80)
            }
            resultList.addView(tv)
            return
        }

        val inflater = LayoutInflater.from(this)
        for (rec in items) {
            val row = inflater.inflate(R.layout.item_result, resultList, false)
            row.findViewById<TextView>(R.id.tvName).text = rec.name
            row.findViewById<TextView>(R.id.tvWxid).text =
                if (rec.wxid.isBlank()) "微信号未记录" else rec.wxid

            val badge = row.findViewById<TextView>(R.id.tvStatus)
            badge.text = rec.status.label
            val (bg, fg) = badgeStyle(rec.status)
            badge.setBackgroundResource(bg)
            badge.setTextColor(fg)

            row.setOnLongClickListener {
                val text = if (rec.wxid.isBlank()) rec.name else "${rec.name}  ${rec.wxid}"
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("好友", text))
                Toast.makeText(this, "已复制：$text", Toast.LENGTH_SHORT).show()
                true
            }
            resultList.addView(row)

            val divider = View(this)
            divider.setBackgroundColor(0xFFF0F1F3.toInt())
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            lp.leftMargin = 16
            lp.rightMargin = 16
            resultList.addView(divider, lp)
        }
    }

    private fun order(s: FriendStatus): Int = when (s) {
        FriendStatus.DELETED -> 0
        FriendStatus.BLOCKED -> 1
        FriendStatus.ACCOUNT_ABNORMAL -> 2
        FriendStatus.UNKNOWN -> 3
        FriendStatus.FAILED -> 4
        FriendStatus.SKIPPED -> 5
        FriendStatus.UNVERIFIED -> 6
        FriendStatus.NORMAL -> 7
    }

    private fun badgeStyle(s: FriendStatus): Pair<Int, Int> = when (s) {
        FriendStatus.DELETED -> R.drawable.bg_badge_red to 0xFFD93025.toInt()
        FriendStatus.BLOCKED -> R.drawable.bg_badge_orange to 0xFFC77800.toInt()
        FriendStatus.ACCOUNT_ABNORMAL -> R.drawable.bg_badge_orange to 0xFFC77800.toInt()
        FriendStatus.UNKNOWN -> R.drawable.bg_badge_orange to 0xFFC77800.toInt()
        FriendStatus.FAILED -> R.drawable.bg_badge_gray to 0xFF6B7280.toInt()
        FriendStatus.SKIPPED -> R.drawable.bg_badge_gray to 0xFF6B7280.toInt()
        FriendStatus.UNVERIFIED -> R.drawable.bg_badge_gray to 0xFF6B7280.toInt()
        FriendStatus.NORMAL -> R.drawable.bg_badge_green to 0xFF1AAD19.toInt()
    }
}
