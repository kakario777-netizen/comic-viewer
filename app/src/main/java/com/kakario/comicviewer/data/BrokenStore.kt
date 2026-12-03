package com.kakario.comicviewer.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 깨진 자료 목록. 깨진 파일은 각 폴더의 숨김 폴더(.comicviewer_broken)로 옮겨 두고 책장에는 안 보이게 하며,
 * 여기 기록해서 설정 > 깨진 자료에서 모아 보고 지울 수 있게 한다.
 */
class BrokenStore private constructor(context: Context) {
    data class Item(
        val id: Long,
        val serverId: Long?,   // null = 내 폰
        val path: String,      // 지금 있는 곳 (숨김 폴더 안)
        val name: String,      // 원래 이름
        val folder: String,    // 원래 있던 폴더
        val reason: String,
        val size: Long,
        val time: Long,
    )

    private val prefs = context.getSharedPreferences("broken_items", Context.MODE_PRIVATE)
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<Item>> = _items

    @Synchronized
    fun add(serverId: Long?, path: String, name: String, folder: String, reason: String, size: Long) {
        val item = Item(System.nanoTime(), serverId, path, name, folder, reason, size, System.currentTimeMillis())
        save(_items.value.filter { !(it.serverId == serverId && it.path == path) } + item)
    }

    @Synchronized
    fun remove(ids: Set<Long>) = save(_items.value.filter { it.id !in ids })

    private fun save(list: List<Item>) {
        _items.value = list
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("server", it.serverId ?: -1L).put("path", it.path)
                    .put("name", it.name).put("folder", it.folder).put("reason", it.reason)
                    .put("size", it.size).put("time", it.time)
            )
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun load(): List<Item> = runCatching {
        val arr = JSONArray(prefs.getString("items", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Item(
                o.getLong("id"), o.optLong("server", -1L).takeIf { it >= 0 }, o.getString("path"),
                o.getString("name"), o.getString("folder"), o.optString("reason"),
                o.optLong("size"), o.optLong("time"),
            )
        }
    }.getOrDefault(emptyList())

    companion object {
        @Volatile private var instance: BrokenStore? = null
        fun get(context: Context): BrokenStore =
            instance ?: synchronized(this) { instance ?: BrokenStore(context.applicationContext).also { instance = it } }
    }
}
