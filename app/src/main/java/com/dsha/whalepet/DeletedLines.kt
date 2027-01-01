package com.dsha.whalepet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 最近删除的一条台词：文本、原分类、删除时间。 */
data class DeletedLine(val text: String, val type: WhaleLines.Type, val deletedAt: Long)

/**
 * 「最近删除」存储：保留 30 天内删除的台词，按删除时间倒序。
 * 仍用 whale_pet_prefs，key = deleted_lines（JSON 数组）。
 */
object DeletedLines {
    private const val NAME = "whale_pet_prefs"
    private const val KEY = "deleted_lines"
    const val RETAIN_MS = 30L * 24 * 60 * 60 * 1000

    fun load(ctx: Context): MutableList<DeletedLine> {
        val prefs = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        } catch (t: Throwable) {
            JSONArray()
        }
        val now = System.currentTimeMillis()
        val list = mutableListOf<DeletedLine>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("text", "").trim()
            val type = try {
                WhaleLines.Type.valueOf(o.optString("type", WhaleLines.Type.NORMAL.name))
            } catch (t: Throwable) {
                WhaleLines.Type.NORMAL
            }
            val at = o.optLong("time", 0L)
            if (text.isNotEmpty() && now - at <= RETAIN_MS) {
                list.add(DeletedLine(text, type, at))
            }
        }
        // 顺手清理超过 30 天的记录
        if (list.size != arr.length()) save(ctx, list)
        list.sortByDescending { it.deletedAt }
        return list
    }

    fun save(ctx: Context, list: List<DeletedLine>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("text", d.text)
                put("type", d.type.name)
                put("time", d.deletedAt)
            })
        }
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun add(ctx: Context, text: String, type: WhaleLines.Type) {
        val list = load(ctx)
        list.add(DeletedLine(text, type, System.currentTimeMillis()))
        list.sortByDescending { it.deletedAt }
        save(ctx, list)
    }

    fun remove(ctx: Context, item: DeletedLine) {
        val list = load(ctx)
        list.removeAll { it.text == item.text && it.type == item.type && it.deletedAt == item.deletedAt }
        save(ctx, list)
    }

    /** 剩余保留天数（删除当天算第 30 天）。 */
    fun remainingDays(item: DeletedLine, now: Long = System.currentTimeMillis()): Int {
        val left = item.deletedAt + RETAIN_MS - now
        return if (left <= 0) 0 else ((left + 24L * 60 * 60 * 1000 - 1) / (24L * 60 * 60 * 1000)).toInt()
    }
}
