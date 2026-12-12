package com.qunking.qunview

import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.ContentUris
import android.os.Bundle
import android.provider.Settings
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

/** Shows QunView's local audit log and Android-reported app foreground history. */
class HistoryActivity : Activity() {
    private lateinit var content: TextView
    private lateinit var permissionButton: Button
    private lateinit var videoList: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { text = "QunView History"; textSize = 22f })
        root.addView(TextView(this).apply {
            text = "Records stay on this phone. App usage history is provided by Android after you enable Usage Access. Android may limit which system or protected apps appear."
            textSize = 14f
            setPadding(0, 12, 0, 12)
        })
        permissionButton = Button(this).apply {
            text = "Enable app activity history"
            setOnClickListener { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }
        root.addView(permissionButton)
        root.addView(Button(this).apply {
            text = "Refresh history"
            setOnClickListener { renderHistory() }
        })
        content = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, 16, 0, 24)
        }
        videoList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val historyContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(content)
            addView(TextView(this@HistoryActivity).apply {
                text = "SAVED SCREEN VIDEOS"
                textSize = 18f
                setPadding(0, 20, 0, 8)
            })
            addView(videoList)
        }
        root.addView(ScrollView(this).apply { addView(historyContent) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        renderHistory()
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized) renderHistory()
    }


    private fun renderSavedVideos() {
        videoList.removeAllViews()
        val projection = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME)
        val cursor = contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            MediaStore.Video.Media.DISPLAY_NAME + " LIKE ?",
            arrayOf("QunView-%"),
            MediaStore.Video.Media.DATE_ADDED + " DESC"
        )
        var count = 0
        cursor?.use { rows ->
            val idColumn = rows.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameColumn = rows.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            while (rows.moveToNext()) {
                val id = rows.getLong(idColumn)
                val name = rows.getString(nameColumn) ?: "QunView recording"
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                val videoRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                videoRow.addView(Button(this).apply {
                    text = "Play: " + name
                    setOnClickListener {
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try { startActivity(view) } catch (_: Exception) {
                            content.text = content.text.toString() + "\\nNo video player is available on this phone."
                        }
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                videoRow.addView(Button(this).apply {
                    text = "Delete"
                    setOnClickListener {
                        android.app.AlertDialog.Builder(this@HistoryActivity)
                            .setTitle("Delete this recording?")
                            .setMessage("This permanently deletes the selected QunView video from this phone.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Delete") { _, _ ->
                                val deleted = try { contentResolver.delete(uri, null, null) > 0 } catch (_: Exception) { false }
                                if (deleted) renderSavedVideos()
                                else content.text = content.text.toString() + "\\nCould not delete " + name
                            }.show()
                    }
                })
                videoList.addView(videoRow)
                count++
            }
        }
        if (count == 0) videoList.addView(TextView(this).apply {
            text = "No QunView screen videos saved on this phone yet."
            textSize = 14f
        })
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (android.os.Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun renderHistory() {
        val allowed = hasUsageAccess()
        permissionButton.visibility = if (allowed) android.view.View.GONE else android.view.View.VISIBLE
        val lines = mutableListOf<String>()
        lines += "APP ACTIVITY — LAST 7 DAYS"
        if (allowed) {
            val manager = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
            val end = System.currentTimeMillis()
            val auditPrefs = getSharedPreferences("qunview_audit", MODE_PRIVATE)
            val lastScan = auditPrefs.getLong("usage_last_scan", 0L)
            val start = maxOf(end - TimeUnit.DAYS.toMillis(7), lastScan)
            val events = manager.queryEvents(start, end)
            val event = UsageEvents.Event()
            val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            var added = 0
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val resumed = if (android.os.Build.VERSION.SDK_INT >= 29) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                val paused = if (android.os.Build.VERSION.SDK_INT >= 29) {
                    event.eventType == UsageEvents.Event.ACTIVITY_PAUSED
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_BACKGROUND
                }
                if ((resumed || paused) && event.packageName != null && event.timeStamp > lastScan) {
                    val label = try {
                        val info = packageManager.getApplicationInfo(event.packageName, 0)
                        packageManager.getApplicationLabel(info).toString()
                    } catch (_: Exception) { event.packageName }
                    val action = if (resumed) "Opened" else "Closed / left foreground"
                    lines += formatter.format(Date(event.timeStamp)) + "  •  " + action + ": " + label
                    AuditHistory.recordAt(this, if (resumed) "APP_OPENED" else "APP_LEFT_FOREGROUND", label, event.timeStamp)
                    added++
                }
            }
            auditPrefs.edit().putLong("usage_last_scan", end).apply()
            if (lines.size == 1) lines += "No app activity events were returned by Android."
            else lines += "New events saved to the local QunView audit history: " + added
        } else {
            lines += "Usage Access is not enabled. Tap the button above, select QunView, and allow Usage Access. This is an Android Settings permission, not a repeated pop-up."
        }
        lines += ""
        lines += "QUNVIEW AUDIT EVENTS"
        lines += AuditHistory.read(this).ifEmpty { listOf("No QunView events recorded yet.") }
        content.text = lines.joinToString("\n")
        renderSavedVideos()
    }
}