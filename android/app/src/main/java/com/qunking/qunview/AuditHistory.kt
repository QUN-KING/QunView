package com.qunking.qunview

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Local, owner-only audit history. No event data is uploaded to the signaling server. */
object AuditHistory {
    private const val PREFS = "qunview_audit"
    private const val KEY_EVENTS = "events"
    private const val MAX_EVENTS = 1500

    fun record(context: Context, type: String, details: String = "") =
        recordAt(context, type, details, System.currentTimeMillis())

    @Synchronized
    fun recordAt(context: Context, type: String, details: String, timestamp: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = try { JSONArray(prefs.getString(KEY_EVENTS, "[]")) } catch (_: Exception) { JSONArray() }
        val next = JSONArray()
        val start = (old.length() - MAX_EVENTS + 1).coerceAtLeast(0)
        for (i in start until old.length()) next.put(old.getJSONObject(i))
        next.put(JSONObject().put("time", timestamp)
            .put("type", type.take(80)).put("details", details.take(300)))
        prefs.edit().putString(KEY_EVENTS, next.toString()).apply()
    }

    fun read(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val events = try { JSONArray(prefs.getString(KEY_EVENTS, "[]")) } catch (_: Exception) { JSONArray() }
        val formatter = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
        return (events.length() - 1 downTo 0).mapNotNull { i ->
            try {
                val item = events.getJSONObject(i)
                formatter.format(Date(item.optLong("time"))) + "  •  " +
                    item.optString("type") + if (item.optString("details").isBlank()) "" else " — " + item.optString("details")
            } catch (_: Exception) { null }
        }
    }
}