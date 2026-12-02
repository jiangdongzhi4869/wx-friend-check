package com.hellcat.wxfriendcheck

import android.content.Context

/**
 * 批量扫描调度器。
 *
 * 遍历策略（重要，决定不会漏人/重复）：
 *   1. 进入通讯录，从顶部开始，把「当前屏可见的项」按顺序处理掉。
 *   2. 处理完当前屏，就往下「分页」滚动一屏，重新收集。
 *   3. 用「已处理集合」去重 —— 滚动时上下屏会有重叠，去重靠昵称。
 *   4. 滚到底（内容不再变化且没新名字）就结束。
 *
 * 不用「直接跳到第 N 个」的方式，因为微信通讯录没有稳定的索引 API，
 * 而且跳转会打乱滚动位置。
 *
 * 断点续跑：每检测完一个就落盘，重开 App 能接着来。
 */
class Scanner(private val ctx: Context) {

    private val done = HashSet<String>()

    /** 最近一次「有进展」的时间戳（毫秒），用于卡住检测。 */
    private val lastBeat = java.util.concurrent.atomic.AtomicLong(0)

    @Volatile private var flow: WxFlow? = null

    /** 扫描期间的屏幕常亮锁，结束/停止时在 finally 释放。 */
    @Volatile private var wakeLock: android.os.PowerManager.WakeLock? = null

    fun start() {
        val svc = Running.service
        if (svc == null) {
            Logx.e("无障碍服务未连接，无法开始")
            return
        }
        if (Running.running || Running.busy) {
            Logx.w("已有任务在跑，忽略")
            return
        }
        // ★ 启动线程之前就置位，UI 不会出现“点了开始但按钮还能再点”的窗口
        Running.running = true
        Running.stopRequested = false
        // ★ 2026-12-02：扫描期间让屏幕常亮，避免自动锁屏把无障碍操作挡在锁屏界面。
        //   结束/停止在 finally 释放；给 6 小时上限兜底，防止异常情况一直亮着。
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "WxFriendCheck:scan"
            ).apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }.onFailure { Logx.w("屏幕常亮申请失败：${it.javaClass.simpleName}") }
        // 微信在前台时也能直接暂停/停止，不用切回 App
        runCatching { svc.showControlOverlay() }
        val f = WxFlow(svc)
        flow = f

        runCatching {
            Thread({
                try {
                    runScan(f)
                } catch (t: Throwable) {
                    Logx.e("扫描异常终止", t)
                } finally {
                    runCatching { svc.hideControlOverlay() }
                    releaseWakeLock()
                    Running.running = false
                    Store.save(ctx)
                    Running.notifyUi()
                    Logx.i("扫描结束，共 ${Store.total()} 条结果")
                }
            }, "WxScan").start()
        }.onFailure {
            releaseWakeLock()
            Running.running = false
            Logx.e("扫描线程启动失败", it)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun runScan(f: WxFlow) {
        Running.paused = false
        lastBeat.set(System.currentTimeMillis())

        // 卡住检测：30 秒没有任何进展就报一次，方便判断是慢还是真卡死
        Thread({
            while (Running.running) {
                try {
                    Thread.sleep(30_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!Running.running) break
                val silent = System.currentTimeMillis() - lastBeat.get()
                if (silent >= 30_000) {
                    Logx.w("仍在处理 ${Running.currentTarget}：${silent / 1000} 秒没有进展")
                }
            }
        }, "WxWatch").start()

        if (Store.total() == 0) Store.begin()

        if (!f.ensureWechat()) {
            Logx.e("无法打开微信")
            return
        }
        if (!f.gotoContactList()) {
            Logx.e("进不了通讯录")
            return
        }

        // ★ 必须先回到列表顶端，否则会漏掉当前屏上方的好友
        Logx.i("回到通讯录顶部…")
        f.scrollToTop()

        // 已有结果视为已处理，支持续跑；
        // ★ 失败 / 无法判定的不跳过，下次自动重查（否则一旦快速失败就永久记为失败）
        val all = Store.all()
        all.filter {
            it.status != FriendStatus.FAILED && it.status != FriendStatus.UNKNOWN &&
                !(it.status.isAbnormal && it.wxid.isEmpty())   // 异常好友缺微信号的，重扫补齐
        }.forEach { done.add(Store.keyOf(it)) }
        val retry = all.count {
            it.status == FriendStatus.FAILED || it.status == FriendStatus.UNKNOWN ||
                (it.status.isAbnormal && it.wxid.isEmpty())
        }
        if (done.isNotEmpty()) Logx.i("续跑：跳过已检测的 ${done.size} 位")
        if (retry > 0) Logx.i("本次会重查上次失败/无法判定的 $retry 位")

        var round = 0
        var idleRounds = 0
        var endSeen = false     // 是否已看到底部「XX个朋友」标记
        var endScrolls = 0      // 看到标记之后又滑了几次
        var sessionCount = 0    // 本次会话新检测的数量（试跑条数按它算，续跑不受影响）
        var lastSaveAt = 0L     // 落盘节流：最多每 30 秒写一次全量
        var limitHit = false    // 停止原因：达到试跑上限（区别于用户点停止）
        var gotoFails = 0       // 连续回不到通讯录的次数，防止服务被重绑后无限空转

        while (!Running.stopRequested) {
            round++
            // 回到通讯录顶层再收集，避免滚动位置漂移
            if (!f.gotoContactList()) {
                gotoFails++
                Logx.w("第 $round 轮回不到通讯录，重试（$gotoFails/15）")
                if (gotoFails >= 15) {
                    Logx.e("连续 15 次回不到通讯录，终止扫描（无障碍服务可能已断开）")
                    break
                }
                f.sleep(1000)
                continue
            }
            gotoFails = 0

            // ★ 同名好友按「本屏出现顺序」编号：第一屏看到两个张三就是 张三#0、张三#1，
            //   分别检测、分别落盘，不再互相覆盖或漏掉第二个。
            val rawNames = f.visibleContacts()
            val seen = HashMap<String, Int>()
            val names = mutableListOf<Pair<String, Int>>()
            for (n in rawNames) {
                val idx = seen.getOrDefault(n, 0)
                seen[n] = idx + 1
                if ("$n#$idx" !in done) names.add(n to idx)
            }
            lastBeat.set(System.currentTimeMillis())
            // 诊断：连标题一起打印，确认采集时确实在通讯录页
            Logx.i(
                "第 $round 轮：标题=${f.topTitle()} 本屏待测 ${names.size} 位：" +
                    names.take(10).joinToString(" | ") { it.first }
            )

            // ★ 2026-12-01：底部「XX个朋友」是列表末尾的可靠标志，看到后最多再滑两次就收工
            if (!endSeen && f.friendCountVisible()) {
                endSeen = true
                Logx.i("看到底部「个朋友」标记，再滑 2 次确认后结束")
            }

            if (names.isEmpty()) {
                // 本屏都测过了，往下滚。
                // ★ 2026-11-30：不能把「本轮没有待测」当成空转 —— 续跑时中间
                //   全是已测的人很正常。只有「滚完画面没变化」才算一次空转。
                if (endSeen) {
                    endScrolls++
                    if (endScrolls > 2) {
                        Logx.i("已到通讯录末尾（朋友总数标记），结束扫描")
                        break
                    }
                }
                val before = f.visibleContacts()
                if (!f.scrollDown()) {
                    Logx.i("已滚到底")
                    break
                }
                f.sleep(700)
                val after = f.visibleContacts()
                if (before == after) {
                    idleRounds++
                    if (idleRounds >= 3) {
                        Logx.i("连续 3 次滚动无变化，认为已到底")
                        break
                    }
                } else {
                    idleRounds = 0
                }
                continue
            }
            idleRounds = 0

            for ((name, seq) in names) {
                if (Running.stopRequested) break
                while (Running.paused && !Running.stopRequested) f.sleep(150)

                if (Running.limit > 0 && sessionCount >= Running.limit) {
                    Logx.i("本次已达上限 ${Running.limit}，停止")
                    limitHit = true
                    Running.stopRequested = true
                    break
                }

                Running.progressDone = done.size
                Running.lastStatusText = "正在检测：$name"
                Running.notifyUi()

                // ★ 2026-12-01：系统重绑无障碍服务时 ops 会短暂为 null，
                //   checkFriend 可能直接抛 IllegalStateException。捕获后按「无法判定」
                //   处理并继续下一轮，不能让一个好友的异常把整趟扫描带崩。
                val st = try {
                    f.checkFriend(name, seq)
                } catch (t: Throwable) {
                    if (Running.stopRequested) break
                    Logx.e("检测 $name 时异常，按无法判定跳过", t)
                    FriendStatus.UNKNOWN
                }
                if (Running.stopRequested) {
                    // 停止是“立即中止”：这条没测完的结果不落盘，避免留下假的 UNKNOWN
                    Logx.w("已停止，当前好友结果不记录")
                    break
                }
                done.add("$name#$seq")
                sessionCount++
                if (Store.hasFinalWxid(f.lastWxid)) {
                    // 同名好友的边界情况：编号漂移可能又把同一个人点了一遍。
                    // 微信号已存在就说明是重复检测，丢弃本条，避免同一条结果出现两次。
                    Logx.w("$name 的微信号已在结果里，判定为重复点击，丢弃本条")
                } else {
                    Store.put(
                        FriendRecord(
                            name = name,
                            seq = seq,
                            status = st,
                            wxid = f.lastWxid,
                            checkedAt = System.currentTimeMillis(),
                        )
                    )
                }
                // ★ 落盘节流：每 30 秒存一次即可，停止时 finally 还有一次兜底保存。
                //   原来每条都全量序列化 + 写盘，好友多时是 O(N²) 的开销。
                if (System.currentTimeMillis() - lastSaveAt > 30_000L) {
                    Store.save(ctx)
                    lastSaveAt = System.currentTimeMillis()
                }
                Running.progressDone = done.size
                Running.lastStatusText = "$name → ${st.label}"
                Running.notifyUi()
                Logx.i("结果：$name = ${st.label}")
                lastBeat.set(System.currentTimeMillis())

                f.sleepInterruptible(Running.stepDelayMs)
            }
        }

        if (Running.stopRequested) {
            if (limitHit) Logx.i("已达到试跑上限，结束本次扫描")
            else Logx.w("已被用户停止")
            // 尽力退回微信主界面，别把手机停在转账页/聊天页
            runCatching { f.backToMainTab() }
        }
    }
}