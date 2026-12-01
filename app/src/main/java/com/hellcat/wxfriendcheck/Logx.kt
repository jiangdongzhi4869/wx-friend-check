package com.hellcat.wxfriendcheck

import android.util.Log
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 极简日志。既写 logcat 也留在内存里给界面展示。
 */
object Logx {
    private const val TAG = "WxFriendCheck"
    private const val MAX = 800

    private val lines = ArrayDeque<String>()

    @Volatile
    var listener: ((String) -> Unit)? = null

    // DateTimeFormatter 线程安全，可复用；SimpleDateFormat 每次 new 既慢又易错
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    private fun ts(): String = LocalTime.now().format(timeFmt)

    private fun push(level: String, uiMsg: String, logMsg: String = uiMsg) {
        val line = "[${ts()}] $level $uiMsg"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        Log.println(
            when (level) {
                "E" -> Log.ERROR
                "W" -> Log.WARN
                else -> Log.INFO
            }, TAG, logMsg
        )
        listener?.invoke(line)
    }

    fun i(msg: String) = push("I", msg)
    fun w(msg: String) = push("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        push("E", if (t == null) msg else "$msg: ${t.javaClass.simpleName}: ${t.message}")
    }

    /** 界面日志显示原文，Logcat 只写脱敏文本。 */
    fun iSafe(raw: String, masked: String) = push("I", raw, masked)
    fun wSafe(raw: String, masked: String) = push("W", raw, masked)

    /** 昵称脱敏：首字 + ***，日志/Logcat 里不出现完整好友名。 */
    fun maskName(s: String): String =
        if (s.isBlank()) "***" else s.take(1) + "***"

    /** 微信号脱敏：只留前两位和长度。 */
    fun maskId(s: String): String =
        if (s.isBlank()) "(空)" else "${s.take(2)}***(${s.length}位)"

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}