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

    private fun push(level: String, msg: String) {
        val line = "[${ts()}] $level $msg"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        Log.println(
            when (level) {
                "E" -> Log.ERROR
                "W" -> Log.WARN
                else -> Log.INFO
            }, TAG, msg
        )
        listener?.invoke(line)
    }

    fun i(msg: String) = push("I", msg)
    fun w(msg: String) = push("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        push("E", if (t == null) msg else "$msg: ${t.javaClass.simpleName}: ${t.message}")
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}