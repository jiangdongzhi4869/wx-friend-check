package com.hellcat.wxfriendcheck

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 主无障碍服务。
 *
 * 设计要点：
 * 1. **不靠事件驱动做主逻辑** —— 微信版本变动频繁，事件链不稳定。
 *    这里只用事件做「服务已连上」的通知，真正流程由后台线程轮询界面状态推进。
 * 2. **每次操作后重新抓节点** —— 微信会重建 view 树，缓存的 node 会失效。
 * 3. **每一步都校验到达预期页面** —— 没到就重试，重试失败就放弃这个好友，
 *    绝不硬点（硬点容易点错人，这是这类工具最严重的失误）。
 */
class CheckService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CheckService? = null
            private set

        const val PKG_WECHAT = "com.tencent.mm"
    }

    var ops: NodeOps? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ops = NodeOps(this)
        Running.setService(this)
        Logx.i("无障碍服务已连接")
        // 重绑（系统回收/测试自动化）后把悬浮条挂回来，扫描才能继续控制
        if (Running.running) runCatching { showControlOverlay() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 只用来感知微信被切到前台，不做重逻辑
    }

    override fun onInterrupt() {
        Logx.w("无障碍服务被中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hideControlOverlay()
        instance = null
        ops = null
        Running.setService(null)
        Logx.w("无障碍服务已断开")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        hideControlOverlay()
        if (instance === this) {
            instance = null
            ops = null
            Running.setService(null)
        }
        Logx.w("无障碍服务已销毁")
        super.onDestroy()
    }

    // ---------- 悬浮控制条（扫描时叠在微信上，暂停/停止不用切回 App） ----------

    private var overlayView: View? = null
    private val uiHandler = Handler(Looper.getMainLooper())

    fun showControlOverlay() {
        uiHandler.post {
            if (overlayView != null) return@post
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val dm = resources.displayMetrics
            val d = dm.density
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding((2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 70f
                    setColor(0xD9000000.toInt())
                }
            }
            val pause = TextView(this).apply {
                text = if (Running.paused) "继续" else "暂停"
                setTextColor(Color.WHITE)
                textSize = 15f
                maxLines = 4
                gravity = Gravity.CENTER
                setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    Running.paused = !Running.paused
                    text = if (Running.paused) "继续" else "暂停"
                }
            }
            val divider = View(this).apply {
                setBackgroundColor(0x55FFFFFF)
                // ★ 注意：这里不能用 MATCH_PARENT —— 竖排时会把整个悬浮窗
                //   撑到 1200px 宽，直接盖住通讯录好友名，点击全被吃掉。
                layoutParams = LinearLayout.LayoutParams((16 * d).toInt(), 2)
            }
            val stop = TextView(this).apply {
                text = "停止"
                setTextColor(0xFFFF6B6B.toInt())
                textSize = 15f
                maxLines = 4
                gravity = Gravity.CENTER
                setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    Running.requestStop()
                    text = "停止中…"
                    isEnabled = false
                }
            }
            bar.addView(pause)
            bar.addView(divider)
            bar.addView(stop)

            // ★ 2026-12-01 用户要求：窄条、文字竖排（一个字一行），少占屏幕。
            //   宽度按一个汉字的实际像素算，换行由 TextView 自己完成。
            val charW = pause.paint.measureText("暂")
            val barW = (charW + 10 * d).toInt()

            // ★ 2026-12-01：贴屏幕右边缘、上下排列，纵向放在屏幕高度 60% 处，
            //   避开通讯录的名字列、聊天输入栏和转账页按钮。
            val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (sbId > 0) resources.getDimensionPixelSize(sbId) else 0
            val lp = WindowManager.LayoutParams(
                barW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = (dm.heightPixels * 0.6f).toInt() - statusBar
            }
            runCatching { wm.addView(bar, lp) }
                .onSuccess { overlayView = bar }
                .onFailure { Logx.w("悬浮控制条添加失败：${it.javaClass.simpleName}") }
        }
    }

    fun hideControlOverlay() {
        uiHandler.post {
            val v = overlayView ?: return@post
            overlayView = null
            runCatching {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
            }
        }
    }

    // ---------- 供引擎调用的能力 ----------

    fun windowsSafe(): List<android.view.accessibility.AccessibilityWindowInfo> =
        try {
            windows ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

    /** 当前焦点应用包名，用来判断是不是跑到微信外面去了。 */
    fun foregroundPackage(): String {
        return try {
            rootInActiveWindow?.packageName?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * 把微信拉到前台。
     *
     * ★ 2026-11-30 实机教训（MIUI / Android 17）：
     *   `getLaunchIntentForPackage` 拿到的 Intent 带 LAUNCHER category，
     *   在这个 ROM 上会被后台启动限制静默拦截，waitUntil 只能等到超时。
     *   而 `adb shell am start -n com.tencent.mm/.ui.LauncherUI` 可以正常拉起。
     *   → 改成绩：**显式指定 LauncherUI**，并尝试多种 flag 组合。
     */
    fun launchWechat(): Boolean {
        val attempts = listOf(
            // ① 显式 ComponentName + NEW_TASK
            Intent().apply {
                component = android.content.ComponentName(PKG_WECHAT, "com.tencent.mm.ui.LauncherUI")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                        or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        or Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT
                )
            },
            // ② 显式 ComponentName，不带 extra flag
            Intent().apply {
                component = android.content.ComponentName(PKG_WECHAT, "com.tencent.mm.ui.LauncherUI")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            // ③ 退回系统解析的 launch intent
            runCatching {
                packageManager.getLaunchIntentForPackage(PKG_WECHAT)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }.getOrNull(),
        )

        for ((idx, i) in attempts.withIndex()) {
            if (i == null) continue
            try {
                startActivity(i)
                Logx.i("拉起微信：第 ${idx + 1} 种方式已发送")
                // 给系统一点时间
                Thread.sleep(800)
                if (isWechatForeground()) return true
            } catch (t: Throwable) {
                Logx.e("拉起微信第 ${idx + 1} 种方式失败", t)
            }
        }
        return isWechatForeground()
    }

    /** 判断微信是否在前台。 */
    fun isWechatForeground(): Boolean {
        return try {
            rootInActiveWindow?.packageName?.toString() == PKG_WECHAT
        } catch (_: Throwable) {
            false
        }
    }

    /** 唤醒屏幕并尝试解锁（无密码时有效）。 */
    fun wakeDevice() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "WxFriendCheck:wake"
            )
            wl.acquire(3000)
            try {
                // 给系统留出点亮屏幕的时间，别点亮后立刻放锁导致又熄屏
                Thread.sleep(500)
            } finally {
                if (wl.isHeld) wl.release()
            }
        } catch (t: Throwable) {
            Logx.e("唤醒屏幕失败", t)
        }
        // 注：KeyguardManager.requestDismissKeyguard 需要 Activity，服务里拿不到，
        // 这里不调用。锁屏且有密码时只能靠用户自己解锁，
        // 无密码锁屏则由 GLOBAL_ACTION_HOME 之后的启动流程自然通过。
    }

    fun clickByNode(node: AccessibilityNodeInfo?): Boolean = ops?.click(node) ?: false

    fun gestureByNode(node: AccessibilityNodeInfo?): Boolean = ops?.gestureClick(node) ?: false
}