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
class WxFlow(private val initialSvc: CheckService) {

    /**
     * ★ 2026-12-01 实机教训：系统可能中途重绑无障碍服务（UiAutomation、省电策略等），
     *   旧实例的 rootInActiveWindow 从此永远是 null，扫描会卡死在「拉不起微信」。
     *   所以每次都取当前活着的实例，旧实例只作断线瞬间的兜底。
     */
    private val svc: CheckService
        get() = Running.service ?: initialSvc

    /** 通讯录兜底识别只警告一次，避免刷屏。 */
    @Volatile
    private var fallbackWarned = false

    private val ops: NodeOps
        get() = (Running.service ?: initialSvc).ops
            ?: throw IllegalStateException("无障碍服务未就绪")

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

    /** 最近一次检测中从转账页读到的微信号（可能为空或 wxid_ 开头）。 */
    @Volatile
    var lastWxid: String = ""
        private set

    /** 最近一次打开功能面板时没有「转账」入口 —— 基本就是本人账号/系统会话。 */
    @Volatile
    var lastNoTransferInPanel: Boolean = false
        private set

    /** 全树文字（含离屏），只给支付安全闸用。 */
    fun allRawText(): String = runCatching { ops.allRawText() }.getOrDefault("")

    fun inWechat(): Boolean = svc.foregroundPackage() == CheckService.PKG_WECHAT

    fun ensureWechat(): Boolean {
        if (inWechat()) return true

        Logx.w("不在微信前台，尝试拉起")

        // ★ 2026-11-30 实机教训：直接 startActivity 拉不起来。
        //   Android 10+ 限制后台应用启动 Activity，无障碍服务进程
        //   从后台 startActivity 会被静默丢弃（日志只看到超时）。
        //   正解顺序：先回桌面 → 再 startActivity，此时焦点在 launcher，
        //   Activity 由 launcher 前台流转过来，不受后台启动限制。
        svc.performGlobalAction(
            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
        )
        sleep(400)

        svc.launchWechat()
        if (waitUntil(5000) { inWechat() }) return true

        // 第二次尝试：设备可能锁屏，先唤醒再拉
        Logx.w("首次拉起失败，唤醒后重试")
        svc.wakeDevice()
        sleep(600)
        svc.launchWechat()
        if (waitUntil(6000) { inWechat() }) return true

        // 第三次：从最近任务列表找
        Logx.w("二次拉起失败，尝试从最近任务恢复")
        svc.performGlobalAction(
            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
        )
        sleep(900)
        svc.launchWechat()
        return waitUntil(5000) { inWechat() }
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
    //
    // ★ 2026-11-30 实机教训：**底部 tab 栏在所有主页 tab 下都存在**，
    //   所以不能靠「底部有四个 tab 字」判断在微信首页 —— 通讯录页也有。
    //   正解是看**顶部标题**（rid=text1）：主页=「微信」，通讯录页=「通讯录」，
    //   发现页=「发现」，我=「我」。

    private val tabWords = listOf("微信", "通讯录", "发现", "我")

    /** 读顶部标题文字（rid=text1）。只看屏幕内的节点，避免读到离屏 tab 页的标题。 */
    fun topTitle(): String {
        for (n in runCatching { ops.currentNodes() }.getOrElse { emptyList() }) {
            val rid = n.viewIdResourceName.orEmpty()
            if (rid.endsWith("/text1")) {
                if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
                val t = n.text?.toString().orEmpty()
                if (t.isNotBlank()) return t
            }
        }
        // 兜底：按 NodeIds 候选
        val node = runCatching { ops.findByIds(NodeIds.TOP_TITLE) }.getOrNull()
        return node?.text?.toString().orEmpty()
    }

    /** 是否在微信**首页**（会话列表）。必须标题是「微信」，不能只看 tab 栏。 */
    fun isMainTabBar(t: String = ""): Boolean {
        val title = topTitle()
        return title == "微信"
    }

    /** 是否在**通讯录列表**页。 */
    fun isContactList(t: String = ""): Boolean {
        val title = topTitle()
        // ★ 标题读到了就以标题为准：离屏 tab 页的文字会让下面的特征判断误报
        if (title.isNotBlank()) return title == "通讯录"
        // 兜底：没读到标题时看特征条目
        val txt = if (t.isEmpty()) allText() else t
        return txt.contains("新的朋友") && (txt.contains("群聊") || txt.contains("标签"))
    }

    /** 底部 tab 是否可见（判断「还在微信主框架里」）。 */
    fun hasTabBar(t: String = ""): Boolean {
        val txt = if (t.isEmpty()) allText() else t
        return tabWords.count { txt.contains(it) } >= 3
    }

    /** 好友资料页：有「发消息」按钮。 */
    fun isProfile(t: String): Boolean = t.contains(WxTexts.SEND_MESSAGE)

    /** 聊天页：优先用聊天页独有的「更多功能按钮」描述，输入栏文案作辅助。 */
    fun isChatting(t: String): Boolean =
        t.contains(WxTexts.MORE_BTN_DESC) ||
            (t.contains("按住") && (t.contains("说话") || t.contains("转文字")))

    /** 转账页：「转账给 XXX」。 */
    fun isRemittance(t: String): Boolean = t.contains("转账给")

    // ---------- 导航 ----------

    fun backToMainTab(maxTries: Int = 6): Boolean {
        // ★ 2026-11-30 实机教训（血泪）：
        //   微信刚被拉起时界面还没加载完，此时 isMainTabBar() 返回 false，
        //   原逻辑就立刻按 BACK —— 而 BACK 在「微信还没进首页」时
        //   等于**直接退出微信回到桌面**，整个流程就此崩溃。
        //   日志证据：result=2 拉起成功，4 秒后前台变回 miui.home.launcher。
        //
        //   修法：
        //   1. 先等微信界面稳定（能抓到微信的节点）再判断
        //   2. 按 BACK 之前**必须确认当前仍在微信内**，否则先把微信拉回来

        // 第一次调用时给微信留出冷启动时间
        if (!inWechat()) {
            if (!ensureWechat()) {
                Logx.w("backToMainTab：微信不在前台且拉不回来")
                return false
            }
        }
        // 等界面真的画出来（最多 4 秒）
        waitUntil(4000) {
            val t = runCatching { allText() }.getOrDefault("")
            t.isNotBlank() && hasTabBar(t)
        }

        repeat(maxTries) {
            if (Running.stopRequested) return false

            val t = runCatching { allText() }.getOrDefault("")
            if (isMainTabBar(t) && !isRemittance(t)) return true

            // ★ 关键保护：不在微信里就绝不按 BACK（按了就是退桌面）
            if (!inWechat()) {
                Logx.w("backToMainTab：已不在微信内，重新拉起")
                if (!ensureWechat()) return false
                sleep(900)
                return@repeat
            }

            // ★ 2026-11-30 实机修正：在「通讯录 / 发现 / 我」这些主 tab 上按 BACK
            //   会直接退出微信（不是回「微信」tab）。只要底部 tab 栏还在，
            //   就必须点「微信」tab 回去，不能按 BACK。
            if (hasTabBar(t)) {
                val wxTab = ops.findByText(tabWords[0], exact = true)
                if (wxTab != null && rollUpAndClick(wxTab)) {
                    sleep(250)
                }
                return@repeat
            }

            ops.back()
            sleep(250)
        }

        // 兜底：重新拉起微信再判断
        Logx.w("backToMainTab：重试用尽，重新拉起微信")
        svc.launchWechat()
        sleep(1500)
        return isMainTabBar(allText())
    }

    /** 从首页点到通讯录 tab。 */
    /**
     * ★ 2026-12-01：系统重绑无障碍服务时 ops 会短暂为 null，所有导航都可能
     *   抛 IllegalStateException。对外一律不抛，失败返回 false，让扫描外层重试。
     */
    fun gotoContactList(): Boolean = runCatching { gotoContactListInner() }.getOrDefault(false)

    private fun gotoContactListInner(): Boolean {
        // ★ 2026-11-30：已经在通讯录页就直接用，别再回「微信」tab 再进一次 ——
        //   来回跳会重置列表滚动位置，导致每次只看第一屏。
        if (isContactList()) return true
        if (!backToMainTab()) {
            Logx.w("回不到主界面")
            return false
        }
        // 点「通讯录」tab（底部）
        // ★ 2026-12-01：只认精确匹配。contains 会命中微信内置的「通讯录安全助手」，
        //   点进去后整轮扫描报废。宁可失败重试，也不靠模糊匹配去猜。
        val node = ops.findByText(WxTexts.CONTACTS_TAB, exact = true)
        if (node == null) {
            Logx.w("找不到通讯录入口（界面可能还没加载完）")
            return false
        }
        // ★ 2026-11-30 实机修正：底部 tab 的文字控件（rid=icon_tv）本身不可点击，
        //   可点的是上两层容器（rid=nvt）。直接 ACTION_CLICK 返回 false，
        //   必须沿父链找可点祖先，再不行用手势点坐标。
        val clicked = rollUpAndClick(node)
        if (!clicked) Logx.w("通讯录入口点不动")

        // 通讯录页可能要点一次才加载
        val ok = waitUntil(3000) { isContactList(allText()) }
        if (!ok) {
            // 再点一次（首次进入有时候没反应）—— 同样只认精确匹配
            ops.findByText(WxTexts.CONTACTS_TAB, exact = true)?.let { rollUpAndClick(it) }
            waitUntil(2000) { isContactList(allText()) }
        }
        return isContactList(allText())
    }

    /** 沿父链找到一个可点击的祖先。 */
    private fun clickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var guard = 0
        while (cur != null && guard < 6) {
            if (cur.isClickable) return cur
            cur = try {
                cur.parent
            } catch (_: Throwable) {
                null
            }
            guard++
        }
        return null
    }

    /**
     * 优先用手势点节点坐标，失败再退回可点祖先的 ACTION_CLICK。
     *
     * ★ 2026-11-30 改为手势优先：performAction 是一次同步 binder 调用，
     *   微信页面还在加载时会把检测线程卡住几十秒甚至更久（实测卡过 105 秒）。
     *   dispatchGesture 只是派发事件、不等待微信处理，不会卡线程。
     */
    private fun rollUpAndClick(node: AccessibilityNodeInfo): Boolean {
        if (ops.gestureClick(node)) return true
        clickableAncestor(node)?.let { if (ops.click(it)) return true }
        return false
    }

    fun scrollDown(): Boolean = runCatching {
        // ★ 2026-11-30 实机：ACTION_SCROLL_FORWARD 在微信通讯录上不可靠
        //   （可能作用到外层 ViewPager，列表不动）。改用手势上滑。
        ops.swipeUp()
    }.getOrDefault(false)

    /** 双击顶部「通讯录」标题，让列表瞬间回到顶端（微信原生行为）。 */
    private fun doubleTapTitle(): Boolean {
        val node = runCatching { ops.findTopTitleNode(WxTexts.CONTACTS_TAB) }.getOrNull() ?: return false
        val r = android.graphics.Rect()
        try {
            node.getBoundsInScreen(r)
        } catch (_: Throwable) {
            return false
        }
        if (r.width() <= 0 || r.height() <= 0) return false
        return ops.doubleTapAt(r.centerX(), r.centerY())
    }

    /** 通讯录顶部的系统条目「新的朋友」可见 => 列表基本在顶部。 */
    private fun atContactTop(): Boolean = allText().contains("新的朋友")

    /**
     * 把通讯录滚回最顶端。
     * ★ 扫描开始时必须调用：列表可能停在底部，否则当前屏上方的好友会被漏掉。
     *
     * ★ 2026-12-01：双击顶部「通讯录」标题回顶（微信原生行为），
     *   用「新的朋友」是否可见验证；没生效就再双击，不做慢滑兜底。
     */
    fun scrollToTop() {
        repeat(3) {
            if (atContactTop()) return
            if (doubleTapTitle()) {
                sleep(800)
                if (atContactTop()) return
            }
            sleep(300)
        }
        Logx.w("双击标题回顶未生效，当前可能不在列表顶部")
    }

    /** 通讯录底部的「XX个朋友」总数标记是否可见 —— 看到它说明列表已到底。 */
    fun friendCountVisible(): Boolean {
        val re = Regex("\\d+\\s*个朋友")
        for (n in runCatching { ops.currentNodes() }.getOrElse { emptyList() }) {
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            val t = n.text?.toString().orEmpty()
            if (t.isNotEmpty() && re.containsMatchIn(t)) return true
        }
        return false
    }

    // ---------- 单个好友检测 ----------

    /** 当前通讯录页上看得见的好友名（过滤掉系统条目）。
     *
     * ★ 2026-11-30 实机修正：
     *   原来的写法「父节点可点击」会把字母索引 A/B/C 也算成好友，
     *   因为字母索引的外层容器同样可点击 → 会去点一个字母，然后整个流程崩。
     *   正解：**只认 rid 尾部为 kbq 的 TextView**，这是微信通讯录里
     *   真正的联系人名字控件，字母索引是 cfx，系统条目是 obc/n9/srb/dgz。
     */
    fun visibleContacts(): List<String> =
        runCatching { visibleContactsInner() }.getOrDefault(emptyList())

    private fun visibleContactsInner(): List<String> {
        val out = mutableListOf<String>()
        for (n in ops.currentNodes()) {
            val rid = n.viewIdResourceName.orEmpty()
            if (!rid.endsWith("/kbq")) continue      // 只认联系人名字控件
            // ★ 只取屏幕内的：离屏聊天列表同样用 kbq，会被误当成好友
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue

            val t = n.text?.toString()?.trim().orEmpty()
            if (t.isEmpty()) continue
            if (t.length > 30) continue
            if (t in systemEntries) continue
            // 排除纯字母/单字符索引残留
            if (t.length == 1 && t[0].isUpperCase()) continue
            // ★ 2026-12-01：同名好友不去重，保留屏幕上每一个出现（顺序交给 Scanner 编号）
            out.add(t)
        }
        // 兜底：万一微信改版导致 kbq 失效，退回「父节点可点击 + 非字母索引」。
        // 这条路的识别条件更松，可能把分组标题等误当好友，必须显式告警。
        if (out.isEmpty()) {
            if (!fallbackWarned) {
                fallbackWarned = true
                Logx.w("通讯录联系人控件识别失效，已启用兜底识别，结果可能不准")
            }
            for (n in ops.currentNodes()) {
                if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
                val rid = n.viewIdResourceName.orEmpty()
                if (NodeIds.CONTACT_INDEX_LETTER.any { rid.endsWith("/$it") }) continue
                val t = n.text?.toString()?.trim().orEmpty()
                if (t.isEmpty() || t.length > 30 || t in systemEntries) continue
                if (t.length == 1 && t[0].isUpperCase()) continue
                if (tabWords.contains(t)) continue
                if (!n.isClickable && n.parent?.isClickable != true) continue
                out.add(t)
            }
        }
        return out
    }

    /** 当前通讯录页上看得见的好友名（过滤掉系统条目）。 */
    private val systemEntries = setOf(
        "新的朋友", "仅聊天的朋友", "群聊", "标签", "公众号", "服务号",
        "通讯录", "微信", "发现", "我", "搜索", "企业微信联系人", "已注销用户",
        "企业微信通知", "我的企业及企业联系人", "公众号文章",
        // 微信内置的系统联系人，不是好友，检测必然失败
        "微信团队", "文件传输助手", "微信支付", "服务通知", "QQ邮件提醒",
        "通讯录安全助手", "语音提醒", "服务号安全助手", "公众号安全助手"
    )

    /** 当前屏幕上精确匹配该昵称的所有节点，按纵向位置从上到下排序。 */
    private fun exactNameNodes(name: String): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        for (n in ops.currentNodes()) {
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            if (n.text?.toString() != name) continue
            out.add(n)
        }
        return out.sortedBy {
            val r = android.graphics.Rect()
            runCatching { it.getBoundsInScreen(r) }
            r.top
        }
    }

    /**
     * 点开某个好友，进入可转账的位置（聊天页）。
     * @param occurrence 同名好友中第几个（屏幕上从上到下，0 起）。
     */
    fun openFriendChat(name: String, occurrence: Int = 0): Boolean {
        if (!gotoContactList()) return false

        // ★ 2026-12-01：只允许精确匹配。中文昵称的包含关系太常见
        //   （张三/张三丰、王总/王总助理），containment 会静默点错人。
        var list = exactNameNodes(name)
        var scrolls = 0
        while (list.isEmpty() && scrolls < 12) {
            if (!scrollDown()) break
            scrolls++
            sleep(500)
            list = exactNameNodes(name)
        }
        val node = list.getOrNull(occurrence) ?: list.lastOrNull()
        if (node == null) {
            Logx.wSafe(
                "通讯录里找不到精确匹配的 $name（可能是同名或列表变动）",
                "通讯录里找不到精确匹配的 ${Logx.maskName(name)}（可能是同名或列表变动）"
            )
            return false
        }
        // ★ 好友名的 TextView(kbq) 本身不可点击，可点的是外层容器。
        //   直接 performAction 会失败，改用「手势点名字所在坐标」最稳。
        val dbg = android.graphics.Rect()
        node.getBoundsInScreen(dbg)
        Logx.iSafe(
            "点击 $name：bounds=$dbg nodeClick=${node.isClickable} 标题=${topTitle()}",
            "点击 ${Logx.maskName(name)}：bounds=$dbg nodeClick=${node.isClickable} 标题=${topTitle()}"
        )
        val clicked = rollUpAndClick(node)
        if (!clicked) {
            Logx.wSafe("点不开 $name", "点不开 ${Logx.maskName(name)}")
            return false
        }
        // ★ 提速：不再固定等 750ms，页面一出来就走（最多等 2 秒）
        waitUntil(2000) {
            val now = allText()
            isChatting(now) || isProfile(now)
        }

        val t = allText()
        if (isChatting(t)) return true

        // ★ 2026-11-30：点好友后可能停在意外页面（实测进过朋友圈个人页）。
        //   只要不是「资料页 / 聊天页」，立刻退回通讯录，避免后面连续失败。
        if (!isProfile(t)) {
            Logx.wSafe(
                "点 $name 后停在意外页面，退回通讯录",
                "点 ${Logx.maskName(name)} 后停在意外页面，退回通讯录"
            )
            returnToContactList()
            return false
        }

        // 资料页 → 点「发消息」
        val send = ops.findByText(WxTexts.SEND_MESSAGE)
        if (send == null) {
            Logx.w("资料页找不到发消息按钮")
            returnToContactList()
            return false
        }
        // ★ 手势点坐标最稳
        val sent = rollUpAndClick(send)
        if (!sent || !waitUntil(3000) { isChatting(allText()) }) {
            // 再点一次
            ops.findByText(WxTexts.SEND_MESSAGE)?.let { rollUpAndClick(it) }
            if (!waitUntil(2500) { isChatting(allText()) }) {
                Logx.w("进不去聊天页")
                returnToContactList()
                return false
            }
        }
        val inChat = isChatting(allText())
        if (!inChat) {
            Logx.w("$name 最终不在聊天页")
            returnToContactList()
        }
        return inChat
    }

    /** 功能面板的真实标签（实测：相册/拍摄/视频通话/位置/红包/转账/收藏/个人名片）。 */
    private val panelLabels = listOf("相册", "拍摄", "视频通话", "位置", "红包", "收藏", "个人名片")

    /** 功能面板是否真的弹开。 */
    private fun panelOpened(): Boolean {
        val t = allText()
        return panelLabels.count { t.contains(it) } >= 3
    }

    /**
     * 只在功能面板里找图标。
     *
     * ★ 2026-11-30 实机教训（差点点进红包）：
     *   聊天记录里的转账卡片也有「转账」两个字（rid=a46，位于屏幕中部），
     *   原来全页 findByText("转账") 会命中卡片并把它点开。
     *   面板里的标签实测 rid=a12、位于屏幕下半部；两者都要满足才认。
     */
    private fun findPanelItem(label: String): AccessibilityNodeInfo? {
        val half = svc.resources.displayMetrics.heightPixels / 2
        for (n in ops.currentNodes()) {
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            if (n.text?.toString() != label) continue
            if (!n.viewIdResourceName.orEmpty().endsWith("/a12")) continue
            val r = android.graphics.Rect()
            if (runCatching { n.getBoundsInScreen(r) }.isFailure) continue
            if (r.top >= half) return n
        }
        return null
    }

    /** 聊天页 → 转账页。返回是否进去了。 */
    fun openTransferPage(): Boolean {
        // 1. 点右下角「更多功能」按钮（实测 desc="更多功能按钮，已折叠"）
        //    ★ 聊天页刚打开时输入栏可能还没渲染，等最多 3 秒再判定。
        var more: AccessibilityNodeInfo? = null
        waitUntil(3000) {
            more = ops.findByDesc(WxTexts.MORE_BTN_DESC)
                ?: ops.findByIds(NodeIds.CHATTING_MORE)
            more != null
        }
        val moreNode = more
        if (moreNode == null) {
            Logx.w("找不到更多功能按钮")
            return false
        }
        if (!panelOpened()) {
            rollUpAndClick(moreNode)
        }

        // 2. ★ 必须确认面板真的弹开，否则什么都不点（防误点聊天里的卡片）
        if (!waitUntil(2500) { panelOpened() }) {
            Logx.w("功能面板没弹出，放弃（不点聊天内容）")
            return false
        }

        // 3. 只在面板里找「转账」，聊天卡片的「转账」不认
        var transfer = findPanelItem(WxTexts.TRANSFER)
        if (transfer == null) {
            Logx.w("面板里没有转账（本人或系统账号）")
            lastNoTransferInPanel = true
            return false
        }
        // ★ 微信对转账按钮禁用了 ACTION_CLICK，必须手势点击
        ops.gestureClick(transfer)

        if (!waitUntil(4000) { isRemittance(allText()) }) {
            // 只允许再点一次面板里的同一个图标，绝不回退到全页文字搜索
            transfer = findPanelItem(WxTexts.TRANSFER)
            if (transfer != null) ops.gestureClick(transfer)
            waitUntil(3000) { isRemittance(allText()) }
        }
        return isRemittance(allText())
    }

    /**
     * 在转账页判定好友状态。
     * 注意：调用前必须已经在转账页。
     */
    fun judgeOnTransferPage(): FriendStatus {
        val t = allText()

        // ★ 2026-11-30：顺手记录微信号（转账页显示「微信号: xxx」），打标签时用来精确搜索
        lastWxid = Regex("微信号[:：]\\s*([A-Za-z0-9_-]+)")
            .find(t)?.groupValues?.getOrNull(1).orEmpty()

        // ⓪ 进门先过支付闸 —— 万一前面导航出错停在了不该停的页面，直接退
        if (PayGuard.isDanger(allRawText())) {
            Logx.w("⚠ 进入判定时已在支付区（${PayGuard.hitMark(t)}），立即退出")
            escapePaymentArea()
            return FriendStatus.UNKNOWN
        }

        // ① 昵称后带星号真名 → 正常好友，不用转账
        // ★ 2026-11-30：真名回显可能比页面晚出来，在昵称页多等一会儿（最多 2 秒，
        //   相当于原来一步等待的双倍）再决定，避免有真名的好友被多走一遍 0.01 转账。
        if (waitUntil(2000) { allText().contains(WxTexts.REALNAME_MARK) }) {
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

        // ★ 输入金额前再过一次闸：输金额是安全动作，但页面若已在支付区就不该继续
        if (PayGuard.isDanger(allRawText())) {
            Logx.w("⚠ 输入前检测到支付区，退出")
            escapePaymentArea()
            return FriendStatus.UNKNOWN
        }
        if (!ops.inputText(input, "0.01")) {
            Logx.w("金额输入失败（ACTION_SET_TEXT 被拒）")
            escapePaymentArea()
            return FriendStatus.UNKNOWN
        }
        sleep(400)
        // 校验刚写入的那个节点本身，别换一条查找路径读（可能读到别的控件）
        val shown = input.text?.toString().orEmpty()
        val norm = shown.replace(Regex("\\s+"), "")
        if (norm.isNotBlank() && !norm.contains("0.01")) {
            Logx.w("金额未写入（当前长度 ${shown.length}），跳过本好友")
            escapePaymentArea()
            return FriendStatus.UNKNOWN
        }
        sleep(200)

        val btn = ops.findByIds(NodeIds.REMITTANCE_TRANSFER)
            ?: ops.findByText("转账", exact = true)
        if (btn == null) {
            Logx.w("转账页找不到转账按钮")
            return FriendStatus.UNKNOWN
        }

        // ★★ 点击转账前的最后一道闸 —— 这是防止误点支付的关键
        //    只在「确认还在转账金额页」且「没有支付验证特征」时才允许这一下点击
        val gateText = allText()
        if (!isRemittance(gateText) || PayGuard.isDanger(allRawText())) {
            Logx.w("⚠ 点击前页面已不在转账页或已进支付区，取消点击")
            escapePaymentArea()
            return FriendStatus.UNKNOWN
        }

        // ★ 只点这一次。绝不重试转账按钮。
        ops.gestureClick(btn)

        // ③ 读结果。密码页可能在几百毫秒后就出现，轮询间隔要短。
        val deadline = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < deadline) {
            // 用户点「停止」后最多 1 秒内生效，不再等满 9 秒
            if (Running.stopRequested) {
                Logx.w("用户停止：中止当前好友的转账判定")
                if (PayGuard.isDanger(allRawText())) escapePaymentArea()
                return FriendStatus.UNKNOWN
            }
            val now = allText()

            // ★ 支付闸优先：任何支付验证特征一律先处理，不再看别的条件
            if (PayGuard.isDanger(allRawText())) {
                Logx.i("检测到支付密码页（${PayGuard.hitMark(now)}）→ 判决为正常好友，立即退出")
                escapePaymentArea()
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
            // 特指「对方账号被限制」→ 确定是对方异常
            if (now.contains(WxTexts.ABNORMAL_HINT)) {
                Logx.i("对方账号被限制 → 账号异常")
                dismissDialog()
                return FriendStatus.ACCOUNT_ABNORMAL
            }
            // 泛指「交易被拦」→ 原因未知，可能是自己未实名/被风控，不能记到对方头上
            if (now.contains(WxTexts.ABNORMAL_HINT2)) {
                if (now.contains(WxTexts.UNVERIFIED_HINT) || now.contains("请先完成")) {
                    Logx.e("当前账号未实名，无法完成转账校验")
                    dismissDialog()
                    Running.paused = true
                    Running.lastStatusText = "已暂停：当前账号未实名"
                    Running.notifyUi()
                    return FriendStatus.UNVERIFIED
                }
                Logx.w("交易被拦但原因未知 → 无法判定")
                dismissDialog()
                return FriendStatus.UNKNOWN
            }
            sleep(150)
        }
        Logx.w("9 秒内没等到明确结果")
        // 超时也先确保没停在支付区
        if (PayGuard.isDanger(allRawText())) {
            Logx.w("⚠ 超时复查发现支付区，退出")
            escapePaymentArea()
        }
        return FriendStatus.UNKNOWN
    }

    /**
     * 从支付验证区安全撤离。
     *
     * 只发 BACK，不做任何点击 —— 支付页上的任何点击都有风险，
     * 哪怕是「取消」按钮的位置也可能被改版挪动。
     * 连按 BACK 直到脱离支付区或到达主界面。
     */
    fun escapePaymentArea() {
        repeat(5) {
            val t = allRawText()
            if (!PayGuard.isDanger(t)) return
            runCatching { ops.back() }
            sleep(500)
        }
        Logx.w("⚠⚠ 连按 BACK 后仍在支付区，转交用户处理")
    }

    /** 关掉微信的提示弹窗（点「我知道了」）。 */
    fun dismissDialog() {
        val t = allText()
        if (t.contains(WxTexts.I_KNOW)) {
            ops.findByText(WxTexts.I_KNOW)?.let { rollUpAndClick(it) }
            sleep(200)
        }
    }

    /** 从当前页面退回通讯录，准备检查下一个。 */
    fun returnToContactList(): Boolean {
        repeat(6) {
            if (Running.stopRequested) return false
            val t = allText()
            if (isContactList(t)) return true

            // ★ 主框架内不要按 BACK（会退出微信），点「通讯录」tab
            if (hasTabBar(t)) {
                val tab = ops.findByText(WxTexts.CONTACTS_TAB, exact = true)
                if (tab != null && rollUpAndClick(tab)) {
                    if (waitUntil(1500) { isContactList(allText()) }) return true
                }
                return@repeat
            }

            // ★ 2026-12-01 提速：BACK 后不再反复等「通讯录出现」。
            //   转账页→聊天页这一步等不到通讯录，整段等待纯浪费；
            //   改为按页面类型固定等退场动画：转账金额页 / 支付页 1.5 秒，其他页面 0.5 秒。
            val slow = PayGuard.isDanger(t) || isRemittance(t)
            ops.back()
            sleep(if (slow) 1500L else 500L)
        }
        // 兜底：回主界面再进通讯录
        return gotoContactList()
    }

    /** 完整检测一个好友。seq 用于区分同名好友。 */
    fun checkFriend(name: String, seq: Int = 0): FriendStatus {
        Running.currentTarget = name
        Running.notifyUi()
        lastWxid = ""
        lastNoTransferInPanel = false

        // ★ 单个好友的硬预算：超过 90 秒就放弃，避免一个卡死的页面拖垮整轮扫描。
        //   注意：卡在 binder 调用里时无法中断，但调用一返回就会在这里被截住。
        val startedAt = System.currentTimeMillis()
        fun overtime(): Boolean = System.currentTimeMillis() - startedAt > 90_000

        if (!ensureWechat()) return FriendStatus.FAILED

        // ★ 每次开始一个新好友前，先确认没停在支付区。
        //   这里只看可见文字：聊天记录里的「支付密码」字样在离屏页面里也会被全树扫描命中，
        //   用 allRawText 会误停整轮。真正进入转账/支付页后的闸门仍用全树。
        if (PayGuard.isDanger(allText())) {
            Logx.wSafe(
                "⚠ 开始检测 $name 前已在支付区，先撤离",
                "⚠ 开始检测 ${Logx.maskName(name)} 前已在支付区，先撤离"
            )
            escapePaymentArea()
            if (PayGuard.isDanger(allText())) {
                Logx.e("无法脱离支付区，暂停检测，请人工检查手机")
                Running.paused = true
                Running.lastStatusText = "已暂停：检测到支付界面，请人工检查"
                Running.notifyUi()
                return FriendStatus.FAILED
            }
        }

        if (!openFriendChat(name, seq)) {
            Logx.wSafe("$name 打不开聊天", "${Logx.maskName(name)} 打不开聊天")
            return FriendStatus.FAILED
        }

        if (overtime()) {
            Logx.wSafe("$name 处理超过 90 秒，放弃", "${Logx.maskName(name)} 处理超过 90 秒，放弃")
            returnToContactList()
            return FriendStatus.FAILED
        }

        if (!openTransferPage()) {
            if (lastNoTransferInPanel) {
                // 功能面板没有「转账」：本人账号或系统会话，不是检测失败
                Logx.iSafe(
                    "$name 没有转账入口（本人/系统账号），跳过",
                    "${Logx.maskName(name)} 没有转账入口（本人/系统账号），跳过"
                )
                returnToContactList()
                return FriendStatus.SKIPPED
            }
            Logx.wSafe("$name 进不了转账页", "${Logx.maskName(name)} 进不了转账页")
            return FriendStatus.FAILED
        }

        if (overtime()) {
            Logx.wSafe("$name 处理超过 90 秒，放弃", "${Logx.maskName(name)} 处理超过 90 秒，放弃")
            returnToContactList()
            return FriendStatus.FAILED
        }

        val st = judgeOnTransferPage()

        // 收尾：无论结果如何都退回通讯录。
        // ★ 间隔只由 Scanner 循环统一等一次，这里不再重复等（否则实际间隔翻倍）。
        returnToContactList()

        return st
    }
}