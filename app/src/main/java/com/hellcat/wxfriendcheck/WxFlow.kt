package com.hellcat.wxfriendcheck

import android.view.accessibility.AccessibilityNodeInfo

/**
 * 微信页面导航 + 假转账判定。
 *
 * ★ 设计原则：**全部靠可见文案判断当前在哪一页**，不依赖类名和 resource-id。
 *   原因：微信每次发版都会重新生成 resource-id（短随机串），类名也会混淆。
 *   文案是产品经理定的，改版很少动。
 *   resource-id 只在文案定位不到时作为兜底（见 NodeIds）。
 *
 * ★ 安全红线：
 *   - 只输入 0.01 元并点「转账」，**绝不输入支付密码**。
 *   - 一旦检测到支付密码页，立刻 BACK 退出，并记为「正常」。
 *   - 全程不发送任何消息。
 */
class WxFlow(private val svc: CheckService) {

    private val ops: NodeOps
        get() = svc.ops ?: throw IllegalStateException("无障碍服务未就绪")

    // ---------- 基础 ----------

    fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    /** 可被「停止」打断的等待。 */
    fun sleepInterruptible(ms: Long) {
        var left = ms
        while (left > 0 && !Running.stopRequested) {
            val step = minOf(left, 50L)
            sleep(step)
            left -= step
            while (Running.paused && !Running.stopRequested) sleep(100)
        }
    }

    fun allText(): String = runCatching { ops.allText() }.getOrDefault("")

    fun inWechat(): Boolean = svc.foregroundPackage() == CheckService.PKG_WECHAT

    fun ensureWechat(): Boolean {
        if (!inWechat()) {
            Logx.w("不在微信前台，尝试拉起")
            svc.launchWechat()
            waitUntil(6000) { inWechat() }
        }
        return inWechat()
    }

    /** 轮询等待条件成立。 */
    fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (Running.stopRequested) return false
            if (cond()) return true
            sleep(150)
        }
        return cond()
    }

    // ---------- 页面识别 ----------

    private val tabWords = listOf("微信", "通讯录", "发现", "我")

    fun isMainTabBar(t: String): Boolean =
        tabWords.count { t.contains(it) } >= 3

    /** 是否在通讯录列表页：底部有 tab 栏，且能看到「通讯录」+ 有列表项。 */
    fun isContactList(t: String): Boolean =
        t.contains("新的朋友") || t.contains("群聊") || t.contains("标签")

    /** 好友资料页：有「发消息」按钮。 */
    fun isProfile(t: String): Boolean = t.contains(WxTexts.SEND_MESSAGE)

    /** 聊天页：有输入框特征。 */
    fun isChatting(t: String): Boolean =
        t.contains("发送") || t.contains("按住 说话") || t.contains("按住说话")

    /** 转账页：「转账给 XXX」。 */
    fun isRemittance(t: String): Boolean = t.contains("转账给")

    /** 支付密码页 —— 一定要避免，看到就退。 */
    fun isPayPassword(t: String): Boolean =
        t.contains(WxTexts.PWD_HINT) || t.contains("支付密码")

    // ---------- 导航 ----------

    fun backToMainTab(maxTries: Int = 6): Boolean {
        repeat(maxTries) {
            if (!Running.stopRequested) {
                if (isMainTabBar(allText()) && !isRemittance(allText())) {
                    return true
                }
                ops.back()
                sleep(450)
            }
        }
        // 兜底：重新拉起微信
        svc.launchWechat()
        sleep(1200)
        return isMainTabBar(allText())
    }

    /** 从首页点到通讯录 tab。 */
    fun gotoContactList(): Boolean {
        if (!backToMainTab()) {
            Logx.w("回不到主界面")
            return false
        }
        // 点「通讯录」tab（底部）
        val node = ops.findByText(WxTexts.CONTACTS_TAB, exact = true)
            ?: ops.findByText(WxTexts.CONTACTS_TAB)
        if (node == null) {
            Logx.w("找不到通讯录入口")
            return false
        }
        ops.click(node)
        sleep(700)

        // 通讯录页可能要点一次才加载
        val ok = waitUntil(3000) { isContactList(allText()) }
        if (!ok) {
            // 再点一次（首次进入有时候没反应）
            ops.findByText(WxTexts.CONTACTS_TAB)?.let { ops.click(it) }
            sleep(900)
        }
        return isContactList(allText())
    }

    /** 找可滚动的列表容器。 */
    fun findScrollable(): AccessibilityNodeInfo? {
        for (n in ops.currentNodes()) {
            if (n.isScrollable) return n
        }
        return null
    }

    fun scrollDown(): Boolean {
        val s = findScrollable() ?: return false
        return try {
            s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } catch (_: Throwable) {
            false
        }
    }

    // ---------- 单个好友检测 ----------

    /** 当前通讯录页上看得见的好友名（过滤掉系统条目）。 */
    private val systemEntries = setOf(
        "新的朋友", "仅聊天的朋友", "群聊", "标签", "公众号", "服务号",
        "通讯录", "微信", "发现", "我", "搜索", "企业微信联系人", "已注销用户"
    )

    fun visibleContacts(): List<String> {
        val out = mutableListOf<String>()
        for (n in ops.currentNodes()) {
            val t = n.text?.toString()?.trim().orEmpty()
            if (t.isEmpty()) continue
            if (t in systemEntries) continue
            if (t.length > 30) continue
            if (systemEntries.any { t == it }) continue
            // 通讯录列表项一般可点击
            if (!n.isClickable && !(n.parent?.isClickable == true)) continue
            // 排除 tab 栏文字
            if (tabWords.contains(t)) continue
            if (!out.contains(t)) out.add(t)
        }
        return out
    }

    /** 点开某个好友，进入可转账的位置（聊天页）。 */
    fun openFriendChat(name: String): Boolean {
        if (!gotoContactList()) return false

        var node = ops.findByText(name, exact = true) ?: ops.findByText(name)
        var scrolls = 0
        while (node == null && scrolls < 12) {
            if (!scrollDown()) break
            scrolls++
            sleep(500)
            node = ops.findByText(name, exact = true) ?: ops.findByText(name)
        }
        if (node == null) {
            Logx.w("通讯录里找不到 $name")
            return false
        }
        ops.click(node)
        sleep(750)

        val t = allText()
        if (isChatting(t)) return true

        if (isProfile(t)) {
            // 资料页 → 点「发消息」
            val send = ops.findByText(WxTexts.SEND_MESSAGE)
            if (send == null) {
                Logx.w("资料页找不到发消息按钮")
                return false
            }
            ops.click(send)
            if (!waitUntil(3000) { isChatting(allText()) }) {
                // 再点一次
                ops.findByText(WxTexts.SEND_MESSAGE)?.let { ops.click(it) }
                if (!waitUntil(2500) { isChatting(allText()) }) {
                    Logx.w("进不去聊天页")
                    return false
                }
            }
        }
        return isChatting(allText())
    }

    /** 聊天页 → 转账页。返回是否进去了。 */
    fun openTransferPage(): Boolean {
        // 1. 点右下角「更多功能」按钮
        var more = ops.findByDesc(WxTexts.MORE_BTN_DESC)
        if (more == null) more = ops.findByIds(NodeIds.CHATTING_MORE)
        if (more == null) {
            Logx.w("找不到更多功能按钮")
            return false
        }
        ops.click(more)
        sleep(600)

        // 2. 点「转账」
        val transfer = ops.findByText(WxTexts.TRANSFER, exact = true)
            ?: ops.findByIds(NodeIds.CHATTING_TRANSFER)
        if (transfer == null) {
            Logx.w("功能面板里没有转账（可能不是好友/被封禁）")
            ops.back()
            return false
        }
        // ★ 微信对转账按钮禁用了 ACTION_CLICK，必须手势点击
        var ok = ops.gestureClick(transfer)
        if (!ok) ok = ops.click(transfer)
        sleep(900)

        if (!waitUntil(4000) { isRemittance(allText()) }) {
            // 有时要点两次
            val again = ops.findByText(WxTexts.TRANSFER, exact = true)
            if (again != null) {
                ops.gestureClick(again)
                sleep(900)
            }
        }
        return isRemittance(allText())
    }

    /**
     * 在转账页判定好友状态。
     * 注意：调用前必须已经在转账页。
     */
    fun judgeOnTransferPage(): FriendStatus {
        val t = allText()

        // ① 昵称后带星号真名 → 正常好友，不用转账
        if (t.contains(WxTexts.REALNAME_MARK)) {
            Logx.i("昵称后含真名 → 正常")
            return FriendStatus.NORMAL
        }

        // ② 输入 0.01 并点转账
        val input = ops.findEditable()
            ?: ops.findByIds(NodeIds.REMITTANCE_INPUT)
        if (input == null) {
            Logx.w("转账页找不到金额输入框")
            return FriendStatus.UNKNOWN
        }
        ops.inputText(input, "0.01")
        sleep(600)

        val btn = ops.findByIds(NodeIds.REMITTANCE_TRANSFER)
            ?: ops.findByText("转账", exact = true)
        if (btn == null) {
            Logx.w("转账页找不到转账按钮")
            return FriendStatus.UNKNOWN
        }
        ops.gestureClick(btn)
        sleep(1400)

        // ③ 读结果
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            val now = allText()

            if (now.contains(WxTexts.PWD_HINT)) {
                Logx.i("出现支付密码页 → 正常")
                // ★ 绝不输入密码，立刻退出
                ops.back()
                sleep(400)
                return FriendStatus.NORMAL
            }
            if (now.contains(WxTexts.DELETE_HINT) || now.contains(WxTexts.DELETE_HINT2)) {
                Logx.i("提示不是收款方好友 → 已删除")
                dismissDialog()
                return FriendStatus.DELETED
            }
            if (now.contains(WxTexts.BLOCK_HINT)) {
                Logx.i("提示确认好友关系 → 已拉黑")
                dismissDialog()
                return FriendStatus.BLOCKED
            }
            if (now.contains(WxTexts.ABNORMAL_HINT) || now.contains(WxTexts.ABNORMAL_HINT2)) {
                Logx.i("对方账号被限制 → 账号异常")
                dismissDialog()
                return FriendStatus.ACCOUNT_ABNORMAL
            }
            sleep(250)
        }
        Logx.w("5 秒内没等到明确结果")
        return FriendStatus.UNKNOWN
    }

    /** 关掉微信的提示弹窗（点「我知道了」）。 */
    fun dismissDialog() {
        val t = allText()
        if (t.contains(WxTexts.I_KNOW)) {
            ops.findByText(WxTexts.I_KNOW)?.let { ops.click(it) }
            sleep(400)
        }
    }

    /** 从当前页面退回通讯录，准备检查下一个。 */
    fun returnToContactList(): Boolean {
        repeat(6) {
            if (Running.stopRequested) return false
            val t = allText()
            if (isContactList(t)) return true
            ops.back()
            sleep(500)
        }
        // 兜底：回主界面再进通讯录
        return gotoContactList()
    }

    /** 完整检测一个好友。 */
    fun checkFriend(name: String): FriendStatus {
        Running.currentTarget = name
        Running.notifyUi()

        if (!ensureWechat()) return FriendStatus.FAILED

        if (!openFriendChat(name)) {
            Logx.w("$name 打不开聊天")
            return FriendStatus.FAILED
        }

        if (!openTransferPage()) {
            Logx.w("$name 进不了转账页")
            return FriendStatus.FAILED
        }

        val st = judgeOnTransferPage()

        // 收尾：无论结果如何都退回通讯录
        sleepInterruptible(Running.stepDelayMs)
        returnToContactList()

        return st
    }
}