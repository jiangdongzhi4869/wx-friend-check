package com.hellcat.wxfriendcheck

import android.view.accessibility.AccessibilityNodeInfo

/**
 * 给异常好友打标签。
 *
 * 不直接翻通讯录找人，而是用微信号在微信搜索里精确搜索：
 *   首页放大镜 → 搜索微信号 → 点联系人结果 → 校验资料页
 *   → 朋友资料 → 标签 → 勾选「@被删除 / @被拉黑」→ 完成
 *
 * 标签不存在时，先在「通讯录 → 标签 → 新建」里创建。
 */
class Tagger(private val ctx: android.content.Context) {

    private val svc: CheckService
        get() = Running.service ?: throw IllegalStateException("无障碍服务未连接")
    private val ops get() = svc.ops ?: throw IllegalStateException("无障碍服务未就绪")
    private val flow get() = WxFlow(svc)

    @Volatile
    var running = false
        private set

    fun start() {
        if (running || Running.running || Running.busy) {
            Logx.w("打标签：已有任务在跑，忽略")
            return
        }
        running = true
        Running.busy = true
        Thread({ runAll() }, "WxTag").start()
    }

    fun stop() {
        running = false
    }

    private fun runAll() {
        var ok = 0
        var fail = 0
        var lastSaveAt = 0L
        try {
            // 无障碍没连上就立即报错，别再空等几十秒
            if (Running.service == null) {
                Logx.e("打标签：无障碍服务未连接，请到设置里重新开启后再试")
                return
            }
            val all = Store.all().filter { it.status.isAbnormal }
            val targets = all.filter { it.wxid.isNotBlank() && !it.tagged }
            val skipped = all.size - targets.size
            val byId = targets.count { !it.wxid.startsWith("wxid_") }
            val byName = targets.size - byId
            Logx.i("打标签：异常 ${all.size} 位，微信号搜索 $byId 位，昵称搜索 $byName 位，无微信号跳过 $skipped 位")
            if (targets.isEmpty()) return
            if (!flow.ensureWechat()) {
                Logx.e("打标签：拉不起微信")
                return
            }
            // ★ 一次进出标签页：检查/新建两个标签 + 读现有成员
            val already = prepareTags()
            // already 是「昵称 → 标签里的出现次数」：同名好友在标签里有一个，
            // 就只跳过一个，另一个仍然要打，不能整组跳过。
            val remaining = already.toMutableMap()
            val todo = mutableListOf<FriendRecord>()
            for (rec in targets) {
                val c = remaining[rec.name] ?: 0
                if (c > 0) remaining[rec.name] = c - 1 else todo.add(rec)
            }
            Logx.i("打标签：已在标签里的 ${already.values.sum()} 位跳过，本次处理 ${todo.size} 位")
            if (todo.isEmpty()) return

            for ((i, rec) in todo.withIndex()) {
                if (!running) break
                val query = if (rec.wxid.startsWith("wxid_")) rec.name else rec.wxid
                Logx.i("打标签 ${i + 1}/${todo.size}：${rec.name}（搜索：$query）")
                if (tagOne(rec, query)) {
                    ok++
                    rec.tagged = true
                    // 与 Scanner 一致：最多 15 秒写一次全量，结束/异常时在 finally 兜底
                    val now = System.currentTimeMillis()
                    if (now - lastSaveAt > 15_000L) {
                        Store.save(ctx)
                        lastSaveAt = now
                    }
                } else {
                    fail++
                    // 失败也回主界面，避免停在聊天页/资料页让用户以为卡死
                    backToMain()
                }
                flow.sleep(600)
            }
        } catch (t: Throwable) {
            Logx.e("打标签异常终止", t)
        } finally {
            Store.save(ctx)
            running = false
            Running.busy = false
            Running.notifyUi()
            Logx.i("打标签结束：成功 $ok，失败 $fail")
        }
    }

    private fun tagOne(rec: FriendRecord, query: String): Boolean {
        if (!openSearch(query)) return false
        if (!openProfile(rec)) return false
        if (!openTagSheet()) return false
        val tag = if (rec.status == FriendStatus.BLOCKED) TAG_BLOCKED else TAG_DELETED
        if (!selectTag(tag)) return false
        if (!tapSheetDone()) return false
        if (!saveRemarkPage()) return false
        flow.sleep(500)
        backToMain()
        return true
    }

    // ---------- 搜索 ----------

    private fun openSearch(wxid: String): Boolean {
        if (!flow.backToMainTab()) {
            Logx.w("打标签：回不到微信首页")
            return false
        }
        // ★ 2026-12-01：右上角放大镜节点自带 content-desc「搜索」，
        //   按描述找图标再手势点击，不再用屏幕比例坐标（换分辨率会点偏）。
        val magnifier = ops.currentNodes().firstOrNull {
            val d = it.contentDescription?.toString().orEmpty()
            d == "搜索" && runCatching { ops.isOnScreen(it) }.getOrDefault(false)
        } ?: ops.findByDesc("搜索")
        if (magnifier == null) {
            Logx.w("打标签：找不到搜索图标")
            return false
        }
        ops.gestureClick(magnifier)
        flow.sleep(1200)
        val edit = ops.currentNodes().firstOrNull {
            it.className?.toString() == "android.widget.EditText" &&
                runCatching { ops.isOnScreen(it) }.getOrDefault(false)
        }
        if (edit == null) {
            Logx.w("打标签：搜索框没出现")
            return false
        }
        ops.inputText(edit, wxid)
        // 微信搜索是边输边出结果，不需要回车
        flow.sleep(1500)
        return true
    }

    private fun openProfile(rec: FriendRecord): Boolean {
        if (!tapContactResult(rec.name)) {
            Logx.w("打标签：搜不到 ${rec.name}（${rec.wxid}）")
            return false
        }
        flow.sleep(1200)

        // ★ 2026-11-30 实测：点击搜索结果进的是「聊天页」，不是资料页。
        //   聊天页里点对方头像才能进资料页。
        if (!flow.allText().contains(rec.wxid)) {
            val avatar = ops.findByDesc("${rec.name}头像", contains = true)
            if (avatar != null) {
                ops.gestureClick(avatar)
                flow.waitUntil(2500) { flow.allText().contains(rec.wxid) }
            }
        }

        // ★ 2026-12-01 实机补齐：空会话（没有聊天记录）里根本看不到头像，
        //   上面的头像路径会卡在聊天页。改走「···」→ 聊天信息 → 头像格。
        if (!flow.allText().contains(rec.wxid)) {
            openChatInfo(rec.name)
        }
        // 头像点完可能还在转场，等微信号出现（最多 4 秒）
        flow.waitUntil(4000) { flow.allText().contains(rec.wxid) }

        val t = flow.allText()
        if (!t.contains(rec.wxid)) {
            // 只记页面标记，不记页面文字/好友名，便于定位是哪一步没走通
            val marks = buildString {
                if (flow.isMainTabBar(t)) append("主界面 ")
                if (t.contains("聊天信息")) append("聊天信息 ")
                if (t.contains("搜索")) append("搜索 ")
                if (t.contains("通讯录标签")) append("标签管理 ")
            }
            Logx.w("打标签：没进到资料页（页面标记：${marks.ifBlank { "未知" }}）")
            return false
        }
        return true
    }

    /**
     * 空会话兜底：点聊天页右上角「···」进「聊天信息」，再点头部最左侧头像格进资料页。
     *
     * ★ 2026-12-01 实测（微信 8.0.80）：聊天页顶部「···」是 ImageView，
     *   描述不是「更多功能」，不能按描述找；聊天信息页的头像也没有「xx头像」描述。
     *   所以按位置找：顶栏右半区最右侧的可点击节点 = 「···」；
     *   聊天信息页头部区域最左侧的可点击格 = 对方头像。
     *   坐标都由节点 bounds 实时算出，不是写死的像素。
     */
    private fun openChatInfo(name: String): Boolean {
        val dm = svc.resources.displayMetrics

        var more: AccessibilityNodeInfo? = null
        var rightMost = -1
        for (n in ops.currentNodes()) {
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            // ★ 2026-12-01 实机教训：无障碍树里混着状态栏窗口（systemui），
            //   状态栏图标可点击且位于右上角，会被当成「···」点下去，
            //   结果把通知栏拉了下来。必须只认微信自己的节点。
            if (n.packageName?.toString() != CheckService.PKG_WECHAT) continue
            if (!n.isClickable) continue
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            if (r.top >= dm.heightPixels * 0.12f) continue       // 只看顶栏
            if (r.left < dm.widthPixels * 0.6f) continue         // 只看右半屏
            if (r.right > rightMost) {
                rightMost = r.right
                more = n
            }
        }
        val moreBtn = more ?: return false
        ops.gestureClick(moreBtn)
        if (!flow.waitUntil(3000) { flow.allText().contains("聊天信息") }) return false
        // 等页面转场动画结束再点头像，否则手势会被动画吞掉
        flow.sleep(1000)

        var avatar: AccessibilityNodeInfo? = null
        var leftMost = Int.MAX_VALUE
        for (n in ops.currentNodes()) {
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            if (n.packageName?.toString() != CheckService.PKG_WECHAT) continue
            if (!n.isClickable) continue
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            if (r.top < dm.heightPixels * 0.12f) continue
            if (r.bottom > dm.heightPixels * 0.30f) continue
            if (r.left < leftMost) {
                leftMost = r.left
                avatar = n
            }
        }
        val target = avatar ?: return false
        val ar = android.graphics.Rect()
        runCatching { target.getBoundsInScreen(ar) }
        Logx.i("打标签：聊天信息页头像 bounds=$ar")
        ops.gestureClick(target)
        flow.sleep(1200)

        // 没跳转就重试一次（转场刚结束、手势可能被吞）
        if (flow.allText().contains("聊天信息")) {
            Logx.w("打标签：头像第一次点击未跳转，重试")
            ops.gestureClick(target)
            flow.sleep(1200)
        }
        // 还不行就点名字标签（同一个头像格内的文字也能进资料页）
        if (flow.allText().contains("聊天信息")) {
            val label = ops.currentNodes().firstOrNull {
                it.text?.toString() == name &&
                    runCatching { ops.isOnScreen(it) }.getOrDefault(false)
            }
            if (label != null) {
                Logx.w("打标签：改点头像下方的名字")
                ops.gestureClick(label)
                flow.sleep(1200)
            }
        }
        return true
    }

    /** 搜索结果里优先点「联系人」分组下的同名条目，避免点到聊天记录/群聊。 */
    private fun tapContactResult(name: String): Boolean {
        val header = ops.findByText("联系人", exact = true)
        if (header != null) {
            val hr = android.graphics.Rect()
            header.getBoundsInScreen(hr)
            var best: android.view.accessibility.AccessibilityNodeInfo? = null
            var bestTop = Int.MAX_VALUE
            for (n in ops.currentNodes()) {
                if (n.text?.toString() != name) continue
                if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
                val r = android.graphics.Rect()
                if (runCatching { n.getBoundsInScreen(r) }.isFailure) continue
                if (r.top > hr.bottom && r.top < hr.bottom + 800 && r.top < bestTop) {
                    best = n
                    bestTop = r.top
                }
            }
            if (best != null) {
                ops.gestureClick(best)
                return true
            }
        }
        val node = ops.findByText(name, exact = true) ?: return false
        ops.gestureClick(node)
        return true
    }

    // ---------- 标签 ----------

    private fun openTagSheet(): Boolean {
        // 主路径：右上角「…」→ 朋友设置 → 设置朋友资料
        var entered = false
        val more = ops.findByDesc("更多信息", contains = false)
        if (more != null) {
            ops.gestureClick(more)
            flow.sleep(900)
            val set = ops.findByText("设置朋友资料", exact = true)
            if (set != null) {
                ops.gestureClick(set)
                flow.sleep(900)
                entered = true
            }
        }
        // 兜底：资料页里的「朋友资料」行
        if (!entered) {
            val info = ops.findByText("朋友资料", exact = true)
            if (info != null) {
                ops.gestureClick(info)
                flow.sleep(900)
                entered = true
            }
        }
        if (!entered) {
            Logx.w("打标签：进不了备注/标签编辑页")
            return false
        }
        // ★「标签」两个字本身不可点，可点的是它下面显示标签值的那一行容器。
        //   已有标签的好友（如显示「西安双松」）也必须点这一行，否则弹层不出现。
        val label = ops.findByText("标签", exact = true)
        if (label == null) {
            Logx.w("打标签：找不到「标签」行")
            return false
        }
        val lr = android.graphics.Rect()
        label.getBoundsInScreen(lr)
        val probeY = lr.bottom + 100
        var row: android.view.accessibility.AccessibilityNodeInfo? = null
        for (n in ops.currentNodes()) {
            if (!n.isClickable) continue
            if (!runCatching { ops.isOnScreen(n) }.getOrDefault(false)) continue
            val r = android.graphics.Rect()
            if (runCatching { n.getBoundsInScreen(r) }.isFailure) continue
            if (r.height() in 1..600 && r.contains(lr.centerX(), probeY)) {
                row = n
                break
            }
        }
        ops.gestureClick(row ?: label)
        flow.sleep(900)
        if (!flow.waitUntil(2500) { flow.allText().contains("选择标签") }) {
            Logx.w("打标签：标签选择弹层没出现")
            return false
        }
        return true
    }

    private fun selectTag(name: String): Boolean {
        val node = ops.findByText(name, exact = true)
        if (node == null) {
            Logx.w("打标签：标签 $name 不存在")
            return false
        }
        // 已经是选中状态就别点，点了反而会取消
        // （minSdk 36：直接用新的三态 checked，弃用的 isChecked 不再需要）
        if (node.isCheckable && node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE) return true
        ops.gestureClick(node)
        flow.sleep(500)
        return true
    }

    /** 标签弹层里的「完成」（位置偏下）。 */
    private fun tapSheetDone(): Boolean {
        val nodes = ops.currentNodes().filter {
            it.text?.toString() == "完成" &&
                runCatching { ops.isOnScreen(it) }.getOrDefault(false)
        }
        val node = nodes.maxByOrNull {
            val r = android.graphics.Rect()
            it.getBoundsInScreen(r)
            r.centerY()
        }
        if (node == null) {
            Logx.w("打标签：找不到弹层「完成」")
            return false
        }
        ops.gestureClick(node)
        flow.sleep(800)
        return true
    }

    /** 设置备注页右上角的「完成」——真正保存标签的地方。 */
    private fun saveRemarkPage(): Boolean {
        val nodes = ops.currentNodes().filter {
            it.text?.toString() == "完成" &&
                runCatching { ops.isOnScreen(it) }.getOrDefault(false)
        }
        val node = nodes.minByOrNull {
            val r = android.graphics.Rect()
            it.getBoundsInScreen(r)
            r.centerY()
        }
        if (node == null) {
            Logx.w("打标签：找不到页面「完成」，标签可能没保存")
            return false
        }
        ops.gestureClick(node)
        flow.sleep(1000)
        return true
    }

    private fun backToMain() {
        repeat(4) {
            if (flow.isMainTabBar(flow.allText())) return
            ops.back()
            flow.sleep(350)
        }
    }

    // ---------- 标签管理：有则复用，无则新建 ----------

    /**
     * 一次访问「通讯录 → 标签」完成三件事：
     *   1. 检查 @被删除 / @被拉黑 是否存在，缺的当场新建；
     *   2. 读出两个标签现有的成员（只取异常好友名单里的名字）；
     *   3. 回通讯录。
     *
     * ★ 2026-12-01：原来每个标签都要单独进出标签页（共 4 次），太啰嗦，合并成 1 次。
     */
    private fun prepareTags(): Map<String, Int> {
        val abnormalNames = Store.all()
            .filter { it.status.isAbnormal }
            .map { it.name }
            .toSet()
        val found = mutableMapOf<String, Int>()
        if (!flow.gotoContactList()) {
            Logx.w("打标签：进不了通讯录")
            return found
        }
        val entry = ops.findByText("标签", exact = true)
        if (entry == null) {
            Logx.w("打标签：找不到通讯录「标签」入口")
            return found
        }
        ops.gestureClick(entry)
        flow.sleep(1200)
        if (!flow.waitUntil(2500) { flow.allText().contains("通讯录标签") }) {
            Logx.w("打标签：打不开标签管理页")
            backToContacts()
            return found
        }

        for (tag in listOf(TAG_DELETED, TAG_BLOCKED)) {
            var node = ops.findByText(tag, exact = true)
            if (node == null) {
                Logx.i("标签 $tag 不存在，自动新建")
                val newBtn = ops.findByText("新建", exact = true)
                if (newBtn == null) {
                    Logx.w("打标签：找不到「新建」")
                    continue
                }
                ops.gestureClick(newBtn)
                flow.sleep(900)
                val edit = ops.currentNodes().firstOrNull {
                    it.className?.toString() == "android.widget.EditText" &&
                        runCatching { ops.isOnScreen(it) }.getOrDefault(false)
                }
                if (edit == null) {
                    Logx.w("打标签：新建标签输入框没出现")
                    continue
                }
                ops.inputText(edit, tag)
                flow.sleep(300)
                val ok = ops.findByText("确定", exact = true)
                if (ok == null) {
                    Logx.w("打标签：新建标签没有「确定」")
                    continue
                }
                ops.gestureClick(ok)
                flow.sleep(1000)
                node = ops.findByText(tag, exact = true)
                if (node == null) {
                    Logx.w("打标签：标签 $tag 创建后仍找不到")
                    continue
                }
                Logx.i("标签 $tag 已创建")
            }

            // 进标签看现有成员，已在里面的异常好友不再处理（同名按次数计）
            ops.gestureClick(node)
            flow.sleep(1200)
            val names = mutableMapOf<String, Int>()
            for (n in ops.currentNodes()) {
                val t = n.text?.toString()?.trim().orEmpty()
                if (t in abnormalNames) names[t] = (names[t] ?: 0) + 1
            }
            for ((k, v) in names) found[k] = (found[k] ?: 0) + v
            Logx.i(
                "标签 $tag 现有成员：" + names.entries.joinToString("、") {
                    if (it.value > 1) "${it.key}×${it.value}" else it.key
                }.ifEmpty { "无" }
            )
            // 从成员列表回标签管理页
            ops.back()
            flow.sleep(700)
            if (!flow.waitUntil(2000) { flow.allText().contains("通讯录标签") }) {
                Logx.w("打标签：从成员列表回不到标签管理页")
                backToContacts()
                return found
            }
        }

        backToContacts()
        return found
    }

    private fun backToContacts() {
        repeat(3) {
            if (flow.isContactList(flow.allText())) return
            ops.back()
            flow.sleep(350)
        }
    }


    private companion object {
        const val TAG_DELETED = "@被删除"
        const val TAG_BLOCKED = "@被拉黑"
    }
}
