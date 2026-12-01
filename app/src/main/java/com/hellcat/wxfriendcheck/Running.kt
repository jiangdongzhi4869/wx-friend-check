package com.hellcat.wxfriendcheck

/**
 * 运行状态：暂停 / 停止 / 当前进度。界面和引擎共享。
 */
object Running {
    @Volatile var running = false

    /** 检测或打标签，任一占用。用于互斥，避免两个引擎同时点微信。 */
    @Volatile var busy = false

    @Volatile var paused = false
    @Volatile var stopRequested = false

    /** 每步之间的间隔（毫秒）。太快会导致页面没跳转就点下一个，直接点错人。 */
    @Volatile var stepDelayMs = 600L

    @Volatile var currentTarget = ""
    @Volatile var progressDone = 0
    @Volatile var progressTotal = 0
    @Volatile var lastStatusText = ""

    /** 只检查前 N 个好友，0 表示不限。用于试跑。 */
    @Volatile var limit = 0

    @Volatile var service: CheckService? = null
        private set

    @Volatile var listener: (() -> Unit)? = null

    fun setService(s: CheckService?) {
        service = s
    }

    fun notifyUi() {
        listener?.invoke()
    }

    fun requestStop() {
        stopRequested = true
        paused = false
    }

    fun reset() {
        running = false
        paused = false
        // 不在这里清 stopRequested：清理由 Scanner.start() 负责，
        // 避免"点停止→立刻点开始"时旧线程读到 false 又继续跑。
        currentTarget = ""
        progressDone = 0
        progressTotal = 0
        lastStatusText = ""
    }
}