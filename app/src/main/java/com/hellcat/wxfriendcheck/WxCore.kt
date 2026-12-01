package com.hellcat.wxfriendcheck

/**
 * 好友关系状态。
 *
 * 判定来源有两条：
 *  A. 转账页昵称后面带星号真名（如「转账给 张三(*三)」）→ 正常好友，不用再转账
 *  B. 点「转账」后微信弹的提示 → 区分被删 / 被拉黑 / 对方账号异常 / 正常
 */
enum class FriendStatus(val label: String) {
    NORMAL("正常"),
    DELETED("已被删除"),
    BLOCKED("已被拉黑"),
    ACCOUNT_ABNORMAL("对方账号异常"),
    UNVERIFIED("自己未实名认证"),
    UNKNOWN("无法判定"),
    SKIPPED("已跳过"),
    FAILED("检测失败");

    /** 是否算「异常」，即对方已经把你删了或拉黑了。 */
    val isAbnormal: Boolean get() = this == DELETED || this == BLOCKED
}

/** 微信页面特征。用类名 + 可见文案的组合判断当前在哪一页。 */
object WxPage {
    const val LAUNCHER = "com.tencent.mm.ui.LauncherUI"          // 微信首页
    const val CONTACT_INFO = "com.tencent.mm.plugin.profile.ui.ContactInfoUI" // 好友资料页
    const val CHATTING = "com.tencent.mm.ui.chatting.ChattingUI" // 聊天页
    const val REMITTANCE = "com.tencent.mm.plugin.remittance.ui.RemittanceUI" // 转账页
    const val DIALOG = "com.tencent.mm.ui.widget.dialog"        // 微信弹窗基类
    const val PAY_PWD = "com.tencent.mm.plugin.wallet.pay.ui.WalletPayUI" // 支付密码页
    const val CONTACT_LIST = "com.tencent.mm.ui.contact.ContactListUI" // 通讯录列表
}

/**
 * 微信页面上的提示文案 → 状态。
 * 这些文案是微信客户端写死的，版本更新一般不会改。
 */
object WxTexts {
    const val DELETE_HINT = "你不是收款方好友"
    const val DELETE_HINT2 = "对方添加你为好友后才能发起转账"
    const val BLOCK_HINT = "请确认你和他（她）的好友关系是否正常"
    const val ABNORMAL_HINT = "对方微信号已被限制登录"
    const val ABNORMAL_HINT2 = "为保障你的资金安全，暂时无法完成交易"
    const val PWD_HINT = "请输入支付密码"
    const val UNVERIFIED_HINT = "实名认证"

    const val CONTACTS_TAB = "通讯录"
    const val SEND_MESSAGE = "发消息"
    const val MORE_BTN_DESC = "更多功能按钮"
    const val TRANSFER = "转账"
    const val I_KNOW = "我知道了"
    const val CANCEL = "取消"

    /** 「转账给 张三(*三)」里的真名标记 */
    const val REALNAME_MARK = "(*"
}

/**
 * ★★ 支付安全闸 ★★
 *
 * 这是整个项目最重要的一段代码。设计原则：**只要当前页面出现任何支付验证特征，
 * 一次点击都不许发出去**，无条件退出。
 *
 * 为什么需要它：
 *   正常好友走到转账页，输 0.01 点「转账」后微信会弹「请输入支付密码」。
 *   如果此时界面焦点恰好落在数字键盘上，或者手势坐标算偏，
 *   理论上存在真的把 0.01 付出去的可能。金额虽小，但性质是真实转账。
 *
 * 微信转账必须过密码/生物识别，模拟点击无法通过生物识别，
 * 所以只要**绝不触碰密码键盘**，就不可能实际扣款。
 * 这道闸就是保证「绝不触碰」。
 */
object PayGuard {
    /** 出现任意一条，即视为支付验证区，禁止一切点击。 */
    private val DANGER_MARKS = listOf(
        "请输入支付密码", "输入支付密码", "支付密码", "确认支付",
        "指纹支付", "面容支付", "验证指纹", "验证面容", "验证指纹以完成",
        "请验证指纹", "请输入密码", "零钱支付", "选择支付方式",
    )

    /** 检查一段界面文本是否处于支付验证区。 */
    fun isDanger(text: String): Boolean = DANGER_MARKS.any { text.contains(it) }

    /** 命中哪一条（用于日志，方便事后核查）。 */
    fun hitMark(text: String): String? = DANGER_MARKS.firstOrNull { text.contains(it) }
}

/**
 * 节点 ID 候选表。
 *
 * 微信每个版本的 resource-id 都会变（微信生成的是短随机名，比如 inh / lg_ / vg），
 * 所以这里对每个关键节点给多个候选，按顺序试。
 * 这是「真实好友」原作者的兼容思路 —— 存一个 id 数组遍历查找。
 *
 * ★ 2026-11-30 实机抓取（微信 8.0.80 / Redmi K80 / 1440x3200）确认的通讯录页 rid：
 *     kbq = 真正的联系人名字      ← 唯一可靠的「这是好友」标志
 *     cfx = 字母索引 A/B/C...     ← 千万别当好友
 *     obc = 新的朋友
 *     n9  = 群聊 / 标签
 *     srb = 公众号 / 服务号
 *     dgz = 企业微信联系人 / 通知
 *   底部 tab 文字 rid=icon_tv，本身不可点击，要点它的父节点 nvt。
 *   顶部标题 rid=text1，主页是「微信」，通讯录页是「通讯录」—— 用它区分页面。
 */
object NodeIds {
    // 通讯录列表里的联系人名字
    val CONTACT_NAME = listOf("kbq")

    // 通讯录里的系统条目（这些不是好友，必须跳过）
    val CONTACT_INDEX_LETTER = listOf("cfx")   // 字母索引
    val CONTACT_NEW_FRIEND = listOf("obc")
    val CONTACT_GROUP_OR_TAG = listOf("n9")
    val CONTACT_OFFICIAL = listOf("srb")
    val CONTACT_ENTERPRISE = listOf("dgz")

    // 顶部标题
    val TOP_TITLE = listOf("text1")

    // 聊天页右上角「更多功能」按钮（微信 8.0.80 实测 desc='更多功能'，优先用 desc 找）
    val CHATTING_MORE = listOf("b3q", "h4y", "a2z")

    // 功能面板里的「转账」按钮
    val CHATTING_TRANSFER = listOf("vg", "e3t", "c8n")

    // 转账页的收款人昵称（"转账给 XXX"）
    val REMITTANCE_USER = listOf("inh", "kz4", "d5w")

    // 转账页金额输入框
    val REMITTANCE_INPUT = listOf("lg_", "ohb", "n7q")

    // 转账页的「转账」按钮
    val REMITTANCE_TRANSFER = listOf("btv", "h4b", "i2p")
}

/**
 * 节点操作封装。
 *
 * ★ 关键：微信对「转账」按钮做了防护，performAction(ACTION_CLICK) 无效，
 *   必须用 dispatchGesture 手势点击。参考实现里明确提到这点。
 */
class NodeOps(private val service: CheckService) {

    /** 取当前界面所有窗口的根节点并合并（弹窗可能在独立 window 里）。 */
    fun roots(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val out = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        service.windows?.forEach { w ->
            try {
                w.root?.let { out.add(it) }
            } catch (_: Throwable) {
            }
        }
        if (out.isEmpty()) {
            try {
                service.rootInActiveWindow?.let { out.add(it) }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    /** 深度遍历所有窗口，返回所有节点。 */
    fun allNodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val acc = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        for (r in roots()) {
            try {
                r.findAccessibilityNodeInfosByViewId("android:id/content")?.forEach { acc.add(it) }
                acc.addAll(r.findAccessibilityNodeInfosByText(".*"))
            } catch (_: Throwable) {
            }
        }
        return acc
    }

    /** 遍历全部后代节点（自己实现 BFS，避免 findAccessibilityNodeInfosByText 的正则开销）。 */
    fun descendants(root: android.view.accessibility.AccessibilityNodeInfo): List<android.view.accessibility.AccessibilityNodeInfo> {
        val acc = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        val queue = java.util.ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard < 4000) {
            guard++
            val n = queue.poll() ?: break
            acc.add(n)
            try {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            } catch (_: Throwable) {
            }
        }
        return acc
    }

    /** 当前界面的全部节点（多窗口合并）。 */
    fun currentNodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val acc = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        for (r in roots()) acc.addAll(descendants(r))
        return acc
    }

    /**
     * ★ 2026-11-30 实机教训：微信主界面会把「微信 / 通讯录 / 发现 / 我」四个 tab 页
     *   同时挂在无障碍树里，非当前页在屏幕外（bounds 出现负数，如 right=-202）。
     *   不过滤可见性的话，会把屏幕外的聊天列表当成通讯录好友。
     */
    fun isOnScreen(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        val r = android.graphics.Rect()
        try {
            node.getBoundsInScreen(r)
        } catch (_: Throwable) {
            return false
        }
        if (r.width() <= 0 || r.height() <= 0) return false
        val dm = service.resources.displayMetrics
        return r.right > 0 && r.left < dm.widthPixels && r.bottom > 0 && r.top < dm.heightPixels
    }

    fun findByText(text: String, exact: Boolean = false): android.view.accessibility.AccessibilityNodeInfo? {
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            val t = n.text?.toString().orEmpty()
            if (t.isNotEmpty() && (if (exact) t == text else t.contains(text))) return n
        }
        return null
    }

    fun findByDesc(desc: String, contains: Boolean = true): android.view.accessibility.AccessibilityNodeInfo? {
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            val d = n.contentDescription?.toString().orEmpty()
            if (d.isNotEmpty() && (if (contains) d.contains(desc) else d == desc)) return n
        }
        return null
    }

    /** 按候选 resource-id 列表依次查找，取第一个命中的。 */
    fun findByIds(candidates: List<String>): android.view.accessibility.AccessibilityNodeInfo? {
        val nodes = currentNodes()
        for (id in candidates) {
            for (n in nodes) {
                if (!isOnScreen(n)) continue
                val rid = n.viewIdResourceName.orEmpty()
                if (rid.endsWith("/$id")) return n
            }
        }
        return null
    }

    fun findByClass(cls: String): android.view.accessibility.AccessibilityNodeInfo? {
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            if (n.className?.toString() == cls) return n
        }
        return null
    }

    fun findEditable(): android.view.accessibility.AccessibilityNodeInfo? {
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            if (n.isEditable) return n
        }
        return null
    }

    /**
     * 屏幕内可见文案的合并文本（页面判断用）。
     * ★ 2026-11-30：微信会把离屏 tab 页也挂在树里，用全树文字判断页面会误判。
     */
    fun allText(): String {
        val sb = StringBuilder()
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            n.text?.toString()?.let { if (it.isNotBlank()) sb.append(it).append('\n') }
            n.contentDescription?.toString()?.let { if (it.isNotBlank()) sb.append(it).append('\n') }
        }
        return sb.toString()
    }

    /** 全树文字（含离屏页面），只给支付安全闸用 —— 宁可多报，不漏报。 */
    fun allRawText(): String {
        val sb = StringBuilder()
        for (n in currentNodes()) {
            n.text?.toString()?.let { if (it.isNotBlank()) sb.append(it).append('\n') }
            n.contentDescription?.toString()?.let { if (it.isNotBlank()) sb.append(it).append('\n') }
        }
        return sb.toString()
    }

    /** 当前窗口的类名（取第一个非空）。 */
    fun currentClassName(): String {
        for (n in currentNodes()) {
            val c = n.className?.toString().orEmpty()
            if (c.isNotEmpty()) return c
        }
        return ""
    }

    // ---------- 动作 ----------

    /** 普通点击。 */
    fun click(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        node ?: return false
        return try {
            node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 手势点击 —— 微信「转账」按钮必须用这个，ACTION_CLICK 会被拦。
     * 返回是否成功派发（不保证页面真的跳了）。
     */
    fun gestureClick(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        node ?: return false
        val rect = android.graphics.Rect()
        try {
            node.getBoundsInScreen(rect)
        } catch (_: Throwable) {
            return false
        }
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val x = rect.centerX().toFloat()
        val y = rect.centerY().toFloat()
        return try {
            val path = android.graphics.Path().apply { moveTo(x, y) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 120L)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            service.dispatchGesture(
                gesture,
                object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {}
                    override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {}
                },
                null
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 屏幕中间滑动一屏。
     *
     * ★ 2026-11-30 实机教训：350ms 的快速滑动会触发 RecyclerView 惯性，
     *   一下翻过一屏多，中间的好友会漏掉。改成 600ms 的慢速短距离滑动，
     *   每屏之间保持大面积重叠，绝不跳过。
     */
    private fun swipe(fromY: Float, toY: Float): Boolean {
        val dm = service.resources.displayMetrics
        val x = dm.widthPixels / 2f
        return try {
            val path = android.graphics.Path().apply {
                moveTo(x, fromY)
                lineTo(x, toY)
            }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
                path, 0L, 600L
            )
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            service.dispatchGesture(gesture, null, null)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 从上往下慢滑（列表回到顶部）。 */
    fun swipeDown(): Boolean {
        val dm = service.resources.displayMetrics
        return swipe(dm.heightPixels * 0.47f, dm.heightPixels * 0.72f)
    }

    /** 从下往上慢滑一屏（通讯录翻页）。 */
    fun swipeUp(): Boolean {
        val dm = service.resources.displayMetrics
        return swipe(dm.heightPixels * 0.72f, dm.heightPixels * 0.47f)
    }

    /** 顶部标题栏里文字为 [text] 的节点（排除底部同名 tab）。 */
    fun findTopTitleNode(text: String): android.view.accessibility.AccessibilityNodeInfo? {
        val dm = service.resources.displayMetrics
        for (n in currentNodes()) {
            if (!isOnScreen(n)) continue
            if (n.text?.toString() != text) continue
            val r = android.graphics.Rect()
            try {
                n.getBoundsInScreen(r)
            } catch (_: Throwable) {
                continue
            }
            if (r.centerY() < dm.heightPixels * 0.2f) return n
        }
        return null
    }

    /** 同一位置快速点两下（微信里双击顶部标题 = 列表回到顶部）。 */
    fun doubleTapAt(x: Int, y: Int): Boolean {
        return try {
            val p1 = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val p2 = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val s1 = android.accessibilityservice.GestureDescription.StrokeDescription(p1, 0L, 55L)
            val s2 = android.accessibilityservice.GestureDescription.StrokeDescription(p2, 150L, 55L)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(s1)
                .addStroke(s2)
                .build()
            service.dispatchGesture(gesture, null, null)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 按屏幕坐标点一下（用于没有文字/描述可定位的图标，如微信搜索放大镜）。 */
    fun tapAt(x: Int, y: Int): Boolean {
        return try {
            val path = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 100L)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            service.dispatchGesture(gesture, null, null)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 给可编辑节点输入文本。 */
    fun inputText(node: android.view.accessibility.AccessibilityNodeInfo?, s: String): Boolean {
        node ?: return false
        return try {
            val args = android.os.Bundle().apply {
                putCharSequence(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    s
                )
            }
            node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Throwable) {
            false
        }
    }

    fun back() {
        try {
            service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (_: Throwable) {
        }
    }
}
