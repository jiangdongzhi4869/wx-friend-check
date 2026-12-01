package com.hellcat.wxfriendcheck

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一条检测结果。 */
data class FriendRecord(
    var name: String,
    /** 同名好友在本屏出现顺序里的序号（0 起），用于区分「张三#0」「张三#1」。 */
    var seq: Int = 0,
    var status: FriendStatus = FriendStatus.UNKNOWN,
    var note: String = "",
    var wxid: String = "",
    var tagged: Boolean = false,
    var checkedAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("seq", seq)
        put("status", status.name)
        put("label", status.label)
        put("note", note)
        put("wxid", wxid)
        put("tagged", tagged)
        put("checkedAt", checkedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): FriendRecord = FriendRecord(
            name = o.optString("name"),
            seq = o.optInt("seq"),
            status = runCatching { FriendStatus.valueOf(o.optString("status")) }
                .getOrDefault(FriendStatus.UNKNOWN),
            note = o.optString("note"),
            wxid = o.optString("wxid"),
            tagged = o.optBoolean("tagged"),
            checkedAt = o.optLong("checkedAt"),
        )
    }
}

/**
 * 结果存储。
 * - 内存里 Map<昵称, 记录>，昵称作为键（微信里同名极少，且我们只用昵称做展示/回溯）
 * - 落盘到 app 私有目录的 results.json（JSON 是本机自包含实现，不引入依赖）
 * - 支持导出 CSV / TXT 到外部 Documents，方便拷到电脑
 */
object Store {
    private val map = LinkedHashMap<String, FriendRecord>()

    @Volatile
    var startedAt: Long = 0L
        private set

    fun begin() {
        startedAt = System.currentTimeMillis()
        map.clear()
    }

    /** 同名好友用 name#seq 作为键，避免互相覆盖。 */
    fun keyOf(rec: FriendRecord): String = "${rec.name}#${rec.seq}"

    @Synchronized
    fun put(rec: FriendRecord) {
        map[keyOf(rec)] = rec
    }

    @Synchronized
    fun all(): List<FriendRecord> = map.values.toList()

    @Synchronized
    fun countBy(status: FriendStatus): Int = map.values.count { it.status == status }

    @Synchronized
    fun total(): Int = map.size

    /**
     * 该微信号是否已有**最终**结果 —— 同名好友被重复点到时用来丢弃重复结果。
     * 失败/无法判定的记录不算，否则重查同一个人时新结果会被自己挡掉。
     */
    @Synchronized
    fun hasFinalWxid(wxid: String): Boolean =
        wxid.isNotBlank() && map.values.any {
            it.wxid == wxid &&
                it.status != FriendStatus.FAILED && it.status != FriendStatus.UNKNOWN
        }

    @Synchronized
    fun abnormal(): List<FriendRecord> = map.values.filter { it.status.isAbnormal }

    // ---------- 落盘 ----------

    private fun file(ctx: Context) = File(ctx.filesDir, "results.json")

    @Synchronized
    fun save(ctx: Context) {
        runCatching {
            val arr = JSONArray()
            map.values.forEach { arr.put(it.toJson()) }
            val root = JSONObject().apply {
                put("startedAt", startedAt)
                put("savedAt", System.currentTimeMillis())
                put("records", arr)
            }
            // ★ 先写临时文件，再用 REPLACE_EXISTING 原子覆盖：
            //   失败时旧文件保持原样，绝不先删旧数据。
            val target = file(ctx)
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(root.toString())
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }.onFailure { Logx.e("保存结果失败", it) }
    }

    /** 载入结果；文件损坏时返回 false（坏文件已改名留底）。 */
    @Synchronized
    fun load(ctx: Context): Boolean {
        val f = file(ctx)
        if (!f.exists()) return true
        return runCatching {
            val root = JSONObject(f.readText())
            startedAt = root.optLong("startedAt")
            val arr = root.optJSONArray("records")
            if (arr != null) {
                map.clear()
                for (i in 0 until arr.length()) {
                    val rec = FriendRecord.fromJson(arr.getJSONObject(i))
                    if (rec.name.isNotBlank()) map[keyOf(rec)] = rec
                }
            }
            Logx.i("已载入上次结果 ${map.size} 条")
            true
        }.getOrElse {
            Logx.e("载入结果失败", it)
            // 损坏的文件改名留底，别静默清空（用户可能还想抢救）
            runCatching { f.renameTo(File(f.parentFile, "results.json.bad")) }
            false
        }
    }

    // ---------- 导出 ----------

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())

    /** 导出统一放 filesDir/exports，FileProvider 只开放这个子目录。 */
    private fun exportDir(ctx: Context): File =
        File(ctx.filesDir, "exports").apply { mkdirs() }

    /** 导出到 app 私有 files 目录，返回文件。 */
    @Synchronized
    fun exportCsv(ctx: Context): File {
        val f = File(exportDir(ctx), "微信单向好友检测_${stamp()}.csv")
        val sb = StringBuilder()
        // 带 BOM，Excel 打开中文不乱码
        sb.append('﻿')
        sb.append("昵称,状态,备注,检测时间\n")
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        for (r in map.values) {
            val t = if (r.checkedAt > 0) fmt.format(Date(r.checkedAt)) else ""
            sb.append(csv(r.name)).append(',')
                .append(csv(r.status.label)).append(',')
                .append(csv(r.note)).append(',')
                .append(csv(t)).append('\n')
        }
        f.writeText(sb.toString())
        return f
    }

    private fun csv(s: String): String {
        if (s.isEmpty()) return ""
        val needs = s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needs) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    /** 只导出异常好友，方便直接去微信删。 */
    @Synchronized
    fun exportAbnormal(ctx: Context): File {
        val f = File(exportDir(ctx), "异常好友名单_${stamp()}.txt")
        val list = map.values.filter { it.status.isAbnormal }
        val sb = StringBuilder()
        sb.append("检测到 ${list.size} 位单向好友（已删你或拉黑你）\n")
        sb.append("导出时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())}\n")
        sb.append("----------------------------------------\n")
        list.forEachIndexed { i, r ->
            sb.append("${i + 1}. ${r.name}  [${r.status.label}]\n")
        }
        f.writeText(sb.toString())
        return f
    }

    @Synchronized
    fun clear() {
        map.clear()
        startedAt = 0L
    }
}