package com.qunking.qunview

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/** Explicitly enabled by the device owner in Android Settings. */
class QunViewAccessibilityService : AccessibilityService() {
    private data class QueuedRemoteCommand(
        val viewerId: String,
        val generation: Long,
        val payload: JSONObject
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var acceptingCommands = true
    @Volatile private var commandGeneration = 0L
    private val authorizedViewerIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // All controllers share one bounded FIFO, so Android never receives
    // overlapping QunView gestures from different approved viewers.
    private val commandQueue = SerialCommandQueue<QueuedRemoteCommand>(MAX_PENDING_COMMANDS) { queued, done ->
        mainHandler.post {
            if (!acceptingCommands || queued.generation != commandGeneration ||
                queued.viewerId !in authorizedViewerIds) {
                done()
            } else {
                dispatchQueuedCommand(queued.payload, done)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // QunView does not inspect or collect window contents.
    }

    override fun onInterrupt() {
        clearPendingRemoteCommands()
        ScreenShareService.revokeRemoteControlForAccessibilityChange()
    }

    fun performRemoteCommand(viewerId: String, command: JSONObject) {
        if (!acceptingCommands || viewerId.isBlank() || viewerId !in authorizedViewerIds) return
        val safeCopy = try {
            JSONObject(command.toString())
        } catch (_: Exception) {
            return
        }
        val accepted = commandQueue.enqueue(QueuedRemoteCommand(viewerId, commandGeneration, safeCopy))
        if (!accepted) Log.w(TAG, "Remote command queue full; rejected command from $viewerId")
    }

    fun authorizeRemoteCommandsForViewer(viewerId: String) {
        if (acceptingCommands && viewerId.isNotBlank()) authorizedViewerIds.add(viewerId)
    }

    fun revokeRemoteCommandsForViewer(viewerId: String) {
        authorizedViewerIds.remove(viewerId)
        commandQueue.removePending { it.viewerId == viewerId }
    }

    fun clearPendingRemoteCommands() {
        commandGeneration += 1L
        authorizedViewerIds.clear()
        commandQueue.clear()
    }

    private fun dispatchQueuedCommand(command: JSONObject, done: () -> Unit) {
        when (command.optString("action")) {
            "back" -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
                done()
            }
            "home" -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                done()
            }
            "tap", "swipe" -> {
                val x1 = normalized(command.optDouble("x1", command.optDouble("x", -1.0)))
                val y1 = normalized(command.optDouble("y1", command.optDouble("y", -1.0)))
                val x2 = normalized(command.optDouble("x2", x1.toDouble()))
                val y2 = normalized(command.optDouble("y2", y1.toDouble()))
                if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                    done()
                    return
                }
                val metrics = resources.displayMetrics
                val path = Path().apply {
                    moveTo(x1 * metrics.widthPixels, y1 * metrics.heightPixels)
                    lineTo(x2 * metrics.widthPixels, y2 * metrics.heightPixels)
                }
                val duration = if (command.optString("action") == "tap") 90L else 350L
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                    .build()
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        done()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        done()
                    }
                }, null)
                if (!dispatched) done()
            }
            else -> done()
        }
    }

    private fun normalized(value: Double): Float =
        if (value.isFinite() && value in 0.0..1.0) value.toFloat() else -1f

    companion object {
        private const val TAG = "QunViewAccessibility"
        private const val MAX_PENDING_COMMANDS = 32

        @Volatile var instance: QunViewAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        acceptingCommands = true
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        acceptingCommands = false
        clearPendingRemoteCommands()
        revokeActiveRemoteControl()
        return super.onUnbind(intent)
    }

    private fun revokeActiveRemoteControl() {
        if (instance === this) {
            instance = null
            // Revoke synchronously; Android can restrict starting background services here.
            ScreenShareService.revokeRemoteControlForAccessibilityChange()
        }
    }

    override fun onDestroy() {
        acceptingCommands = false
        clearPendingRemoteCommands()
        revokeActiveRemoteControl()
        super.onDestroy()
    }
}
