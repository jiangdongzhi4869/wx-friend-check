package com.hellcat.wxfriendcheck

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 只用来感知微信被切到前台，不做重逻辑
    }

    override fun onInterrupt() {
        Logx.w("无障碍服务被中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        ops = null
        Running.setService(null)
        Logx.w("无障碍服务已断开")
        return super.onUnbind(intent)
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

    /** 把微信拉到前台。 */
    fun launchWechat(): Boolean {
        return try {
            val i = packageManager.getLaunchIntentForPackage(PKG_WECHAT)
                ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(i)
            true
        } catch (t: Throwable) {
            Logx.e("拉起微信失败", t)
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
            wl.release()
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