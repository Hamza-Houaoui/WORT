package com.metrowin.launcher.ecosystem

import android.content.Context
import org.json.JSONObject

/**
 * Tracks deletion timestamps ("tombstones") per sync namespace so deleted Notes,
 * Wallet cards, and Vergi records/contacts stay deleted across Ecosystem syncs
 * instead of being resurrected by peers. Entries expire after 30 days.
 */
object SyncTombstones {
    private const val PREF_NAME = "ecosystem_tombstones"
    private const val TTL_MS = 30L * 24L * 60L * 60L * 1000L
    private val lock = Any()

    private fun loadMap(context: Context): MutableMap<String, MutableMap<String, Long>> {
        val raw = context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString("data", null)
            ?: return LinkedHashMap()
        val cutoff = System.currentTimeMillis() - TTL_MS
        val out = LinkedHashMap<String, MutableMap<String, Long>>()
        runCatching {
            val root = JSONObject(raw)
            root.keys().forEach { ns ->
                val obj = root.optJSONObject(ns) ?: return@forEach
                val map = LinkedHashMap<String, Long>()
                obj.keys().forEach { id ->
                    val ts = obj.optLong(id, 0L)
                    if (ts >= cutoff) map[id] = ts
                }
                if (map.isNotEmpty()) out[ns] = map
            }
        }
        return out
    }

    private fun saveMap(context: Context, map: Map<String, Map<String, Long>>) {
        val root = JSONObject()
        map.forEach { (ns, entries) ->
            if (entries.isNotEmpty()) {
                val obj = JSONObject()
                entries.forEach { (id, ts) -> obj.put(id, ts) }
                root.put(ns, obj)
            }
        }
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("data", root.toString())
            .apply()
    }

    fun recordDeleted(context: Context, namespace: String, ids: Iterable<String>, atMs: Long = System.currentTimeMillis()) {
        val list = ids.filter { it.isNotBlank() }
        if (list.isEmpty()) return
        synchronized(lock) {
            val map = loadMap(context)
            val ns = map.getOrPut(namespace) { LinkedHashMap() }
            list.forEach { id ->
                val prev = ns[id] ?: 0L
                if (atMs > prev) ns[id] = atMs
            }
            saveMap(context, map)
        }
    }

    fun clearDeleted(context: Context, namespace: String, ids: Iterable<String>) {
        val list = ids.filter { it.isNotBlank() }.toSet()
        if (list.isEmpty()) return
        synchronized(lock) {
            val map = loadMap(context)
            val ns = map[namespace] ?: return
            var changed = false
            list.forEach { id -> if (ns.remove(id) != null) changed = true }
            if (changed) saveMap(context, map)
        }
    }

    fun deletedAt(context: Context, namespace: String, id: String): Long = synchronized(lock) {
        loadMap(context)[namespace]?.get(id) ?: 0L
    }

    fun isDeleted(context: Context, namespace: String, id: String, itemUpdatedAtMs: Long): Boolean =
        isDeleted(snapshot(context, namespace), id, itemUpdatedAtMs)

    fun isDeleted(tombstones: Map<String, Long>, id: String, itemUpdatedAtMs: Long): Boolean {
        val ts = tombstones[id] ?: 0L
        return ts > 0L && ts >= itemUpdatedAtMs
    }

    fun snapshot(context: Context, namespace: String): Map<String, Long> = synchronized(lock) {
        loadMap(context)[namespace]?.toMap().orEmpty()
    }

    fun exportJson(context: Context): JSONObject = synchronized(lock) {
        val root = JSONObject()
        loadMap(context).forEach { (ns, entries) ->
            val obj = JSONObject()
            entries.forEach { (id, ts) -> obj.put(id, ts) }
            root.put(ns, obj)
        }
        root
    }

    fun mergeJson(context: Context, incoming: JSONObject?) {
        incoming ?: return
        val cutoff = System.currentTimeMillis() - TTL_MS
        synchronized(lock) {
            val map = loadMap(context)
            var changed = false
            incoming.keys().forEach { ns ->
                val obj = incoming.optJSONObject(ns) ?: return@forEach
                val target = map.getOrPut(ns) { LinkedHashMap() }
                obj.keys().forEach { id ->
                    val ts = obj.optLong(id, 0L)
                    if (ts >= cutoff && ts > (target[id] ?: 0L)) {
                        target[id] = ts
                        changed = true
                    }
                }
            }
            if (changed) saveMap(context, map)
        }
    }
}
