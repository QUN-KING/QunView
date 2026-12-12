package com.qunking.qunview

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : ComponentActivity() {
    private var receiverRegistered = false
    private var activityResumed = false
    private val displayedViewerDialogs = mutableSetOf<String>()
    private var startAfterAccessibilitySettings = false
    private var pendingStartAfterNotificationPermission = false
    private var allowRemoteAssistanceForSession = false
    private var allowMicrophoneForSession = false
    private var microphoneChoiceMadeForSession = false
    private var mainButton: Button? = null
    private var remoteAssistanceButton: Button? = null
    private var recordingButton: Button? = null

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val continueStarting = pendingStartAfterNotificationPermission
        pendingStartAfterNotificationPermission = false
        getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
            .putBoolean("notification_permission_asked", true).apply()
        AuditHistory.record(this, "NOTIFICATION_PERMISSION", if (granted) "Granted" else "Denied")
        if (continueStarting) continueStartFlow()
    }

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowMicrophoneForSession = granted
        microphoneChoiceMadeForSession = true
        getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
            .putBoolean("microphone_choice_saved", true)
            .putBoolean("microphone_enabled", granted).apply()
        AuditHistory.record(this, "MICROPHONE_PERMISSION", if (granted) "Granted" else "Denied")
        continueStartFlow()
    }

    private val serviceEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ScreenShareService.ACTION_SESSION_READY -> {
                    val link = intent.getStringExtra(ScreenShareService.EXTRA_VIEWER_LINK) ?: return
                    shareViewerLink(link)
                    refreshMainButton()
                }
                ScreenShareService.ACTION_SHARING_STARTED,
                ScreenShareService.ACTION_SHARING_STOPPED,
                ScreenShareService.ACTION_RECORDING_STATE_CHANGED -> refreshMainButton()
                ScreenShareService.ACTION_VIEWER_REQUEST_PENDING -> {
                    val viewerId = intent.getStringExtra(ScreenShareService.EXTRA_VIEWER_ID)
                    if (activityResumed && viewerId != null) showViewerApprovalDialog(viewerId)
                }
                ScreenShareService.ACTION_ERROR -> {
                    val message = intent.getStringExtra(ScreenShareService.EXTRA_ERROR) ?: "Screen sharing could not start."
                    AlertDialog.Builder(this@MainActivity).setTitle("QunView").setMessage(message).setPositiveButton("OK", null).show()
                    refreshMainButton()
                }
            }
        }
    }

    private val capturePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AuditHistory.record(this, "SCREEN_CAPTURE_PERMISSION", "Granted for this session")
            val service = Intent(this, ScreenShareService::class.java).apply {
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
                putExtra(ScreenShareService.EXTRA_ALLOW_REMOTE_ASSISTANCE, allowRemoteAssistanceForSession)
                putExtra(ScreenShareService.EXTRA_ALLOW_MICROPHONE, allowMicrophoneForSession)
            }
            startForegroundService(service)
            refreshMainButton()
        } else {
            AuditHistory.record(this, "SCREEN_CAPTURE_PERMISSION", "Denied or cancelled")
            refreshMainButton()
            showRequiredChoice()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val title = TextView(this).apply {
            text = "QunView\n\nThe main button starts or stops sharing. Android asks for screen-capture approval each time. If Remote Assistance is enabled, an approved viewer can use Back, Home, Tap and Swipe. Each viewer request explains this before you choose Allow or Deny."
            textSize = 18f
            setPadding(24, 24, 24, 24)
        }
        mainButton = Button(this).apply {
            setOnClickListener {
                if (ScreenShareService.isActive) stopScreenSharing() else beginStartFlow()
            }
        }
        recordingButton = Button(this).apply {
            setOnClickListener { toggleLocalRecording() }
        }
        remoteAssistanceButton = Button(this).apply {
            setOnClickListener { toggleRemoteAssistance() }
        }
        val status = TextView(this).apply {
            text = "Approve viewers here or from the notification. You can stop sharing at any time."
            textSize = 14f
            setPadding(24, 12, 24, 12)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
            addView(title)
            addView(mainButton)
            addView(Button(this@MainActivity).apply {
                text = "View history"
                setOnClickListener { startActivity(Intent(this@MainActivity, HistoryActivity::class.java)) }
            })
            addView(recordingButton)
            addView(remoteAssistanceButton)
            addView(status)
        }
        // Android 15 enforces edge-to-edge for apps targeting API 35.
        // Keep the controls clear of the status bar, cutout and navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(20 + bars.left, 20 + bars.top, 20 + bars.right, 20 + bars.bottom)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        refreshMainButton()

        val filter = IntentFilter().apply {
            addAction(ScreenShareService.ACTION_SESSION_READY)
            addAction(ScreenShareService.ACTION_ERROR)
            addAction(ScreenShareService.ACTION_SHARING_STARTED)
            addAction(ScreenShareService.ACTION_SHARING_STOPPED)
            addAction(ScreenShareService.ACTION_RECORDING_STATE_CHANGED)
            addAction(ScreenShareService.ACTION_VIEWER_REQUEST_PENDING)
        }
        ContextCompat.registerReceiver(this, serviceEvents, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

     }

    private fun refreshMainButton() {
        mainButton?.text = if (ScreenShareService.isActive) "Stop sharing" else "Start sharing"
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        val enabled = preferences.getBoolean("remote_assistance_enabled", false)
        val accessibilityReady = isAccessibilityServiceEnabled()
        recordingButton?.visibility = if (ScreenShareService.isActive) android.view.View.VISIBLE else android.view.View.GONE
        recordingButton?.text = if (ScreenShareService.isRecording) "Stop screen recording" else "Save screen video"
        remoteAssistanceButton?.text = when {
            !enabled -> "Remote Assistance: Off (tap to enable)"
            !accessibilityReady -> "Remote Assistance: Setup required"
            else -> "Remote Assistance: On (tap to turn off)"
        }
    }


    private fun toggleLocalRecording() {
        if (ScreenShareService.isRecording) {
            startService(Intent(this, ScreenShareService::class.java).setAction(ScreenShareService.ACTION_STOP_RECORDING))
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Save screen video on this phone?")
            .setMessage("QunView will save an MP4 of the shared screen in Movies/QunView. The video stays on this phone and is not sent to viewers or uploaded by QunView. Recording is visible while sharing and you can stop it at any time.")
            .setPositiveButton("Start recording") { _, _ ->
                startService(Intent(this, ScreenShareService::class.java).setAction(ScreenShareService.ACTION_START_RECORDING))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleRemoteAssistance() {
        if (ScreenShareService.isActive) {
            AlertDialog.Builder(this)
                .setTitle("Sharing is active")
                .setMessage("Stop sharing before changing Remote Assistance. The new setting will apply to the next session.")
                .setPositiveButton("Stop sharing") { _, _ -> stopScreenSharing() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        val currentlyEnabled = preferences.getBoolean("remote_assistance_enabled", false)
        if (currentlyEnabled && !isAccessibilityServiceEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("Remote Assistance setup")
                .setMessage("Enable QunView remote assistance in Android Accessibility settings, or turn this feature off.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("Turn off") { _, _ ->
                    preferences.edit().putBoolean("remote_assistance_enabled", false).apply()
                    refreshMainButton()
                }
                .setNeutralButton("Cancel", null)
                .show()
            return
        }
        if (currentlyEnabled) {
            preferences.edit().putBoolean("remote_assistance_enabled", false).apply()
            AuditHistory.record(this, "REMOTE_ASSISTANCE_SETTING", "Disabled")
            refreshMainButton()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Enable Remote Assistance?")
            .setMessage("When you approve a viewer, they can use Back, Home, Tap and Swipe on your device. Only approve people you trust. You can turn this off here at any time.")
            .setPositiveButton("Continue") { _, _ ->
                preferences.edit().putBoolean("remote_assistance_disclosure_v1_accepted", true)
                    .putBoolean("remote_assistance_enabled", true).apply()
                AuditHistory.record(this, "REMOTE_ASSISTANCE_SETTING", "Enabled by owner")
                if (isAccessibilityServiceEnabled()) {
                    refreshMainButton()
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stopScreenSharing() {
        startService(Intent(this, ScreenShareService::class.java)
            .setAction(ScreenShareService.ACTION_STOP_SHARING))
        refreshMainButton()
    }

    private fun beginStartFlow() {
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        allowMicrophoneForSession = preferences.getBoolean("microphone_enabled", false) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        microphoneChoiceMadeForSession = preferences.getBoolean("microphone_choice_saved", false)
        // Ask for notification permission at most once. If declined, sharing can
        // still start; viewer requests may need to be handled while QunView is open.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean("notification_permission_asked", false)) {
            pendingStartAfterNotificationPermission = true
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        continueStartFlow()
    }

    private fun areRequiredNotificationsEnabled(): Boolean {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val viewerChannel = manager.getNotificationChannel(ScreenShareService.REQUEST_CHANNEL_ID)
            val sharingChannel = manager.getNotificationChannel(ScreenShareService.CHANNEL_ID)
            if (viewerChannel?.importance == NotificationManager.IMPORTANCE_NONE ||
                sharingChannel?.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    private fun showNotificationPermissionRequired() {
        AlertDialog.Builder(this)
            .setTitle("Notifications are required")
            .setMessage("QunView needs notifications to show viewer approval requests and the Stop sharing control while the app is in the background. Allow notifications in Android App Settings, then tap Start sharing again.")
            .setPositiveButton("Open app settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun continueStartFlow() {
        if (!microphoneChoiceMadeForSession) {
            showMicrophoneChoice()
            return
        }
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        // Require a one-time disclosure even for older installs with a previously saved choice.
        if (!preferences.getBoolean("remote_assistance_disclosure_v1_accepted", false)) {
            showRemoteAssistanceDisclosure()
            return
        }
        allowRemoteAssistanceForSession = preferences.getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
        requestScreenPermission()
    }

    private fun showMicrophoneChoice() {
        AlertDialog.Builder(this)
            .setTitle("Share this phone's audio?")
            .setMessage("If enabled, each viewer you approve can hear the live microphone and supported app/game playback audio while you share. Android may block audio from apps that do not allow playback capture. QunView does not record or save audio. You can continue with screen sharing only.")
            .setPositiveButton("Allow audio") { _, _ ->
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    allowMicrophoneForSession = true
                    microphoneChoiceMadeForSession = true
                    getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
                        .putBoolean("microphone_choice_saved", true)
                        .putBoolean("microphone_enabled", true).apply()
                    continueStartFlow()
                } else {
                    microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
                }
            }
            .setNegativeButton("Screen only") { _, _ ->
                allowMicrophoneForSession = false
                microphoneChoiceMadeForSession = true
                getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
                    .putBoolean("microphone_choice_saved", true)
                    .putBoolean("microphone_enabled", false).apply()
                continueStartFlow()
            }
            .setCancelable(false)
            .show()
    }

    private fun showRemoteAssistanceDisclosure() {
        AlertDialog.Builder(this)
            .setTitle("Remote Assistance — your control")
            .setMessage("If you enable Remote Assistance and allow a viewer request, that viewer can see your shared screen and use Back, Home, Tap and Swipe on your device. Only allow people you trust. You can deny each viewer request or stop sharing at any time. Android Accessibility access is required for these controls. QunView does not read screen text. Screen recording is off by default; the owner can separately start or stop a local MP4 recording, shown in the phone's foreground notification. You can choose screen sharing without remote controls.")
            .setPositiveButton("Enable Remote Assistance") { _, _ ->
                getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
                    .putBoolean("remote_assistance_disclosure_v1_accepted", true)
                    .putBoolean("remote_assistance_enabled", true)
                    .putBoolean("remote_assistance_choice_saved", true).apply()
                if (isAccessibilityServiceEnabled()) {
                    allowRemoteAssistanceForSession = true
                    requestScreenPermission()
                } else {
                    startAfterAccessibilitySettings = true
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            .setNegativeButton("Screen sharing only") { _, _ ->
                getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
                    .putBoolean("remote_assistance_disclosure_v1_accepted", true)
                    .putBoolean("remote_assistance_enabled", false)
                    .putBoolean("remote_assistance_choice_saved", true).apply()
                AuditHistory.record(this, "REMOTE_ASSISTANCE_SETTING", "Screen sharing only")
                allowRemoteAssistanceForSession = false
                requestScreenPermission()
            }
            .setCancelable(false)
            .show()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = packageName + "/" + QunViewAccessibilityService::class.java.name
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        ScreenShareService.pendingViewerRequests().forEach { showViewerApprovalDialog(it) }
        refreshMainButton()
        if (startAfterAccessibilitySettings) {
            startAfterAccessibilitySettings = false
            val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
            allowRemoteAssistanceForSession =
                preferences.getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
            requestScreenPermission()
        }
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    private fun showViewerApprovalDialog(viewerId: String) {
        if (!displayedViewerDialogs.add(viewerId)) return
        val remoteEnabled = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
            .getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
        val message = if (remoteEnabled) {
            "Viewer ${viewerId.take(8)} requests access to your screen. If you allow, they may also request Back, Home, Tap and Swipe control. Only allow someone you trust."
        } else {
            "Viewer ${viewerId.take(8)} requests view-only access to your shared screen. Only allow someone you trust."
        }
        AlertDialog.Builder(this)
            .setTitle("QunView viewer request")
            .setMessage(message)
            .setPositiveButton("Allow") { _, _ ->
                startService(Intent(this, ScreenShareService::class.java)
                    .setAction(ScreenShareService.ACTION_APPROVE_VIEWER)
                    .putExtra(ScreenShareService.EXTRA_VIEWER_ID, viewerId))
                displayedViewerDialogs.remove(viewerId)
            }
            .setNegativeButton("Deny") { _, _ ->
                startService(Intent(this, ScreenShareService::class.java)
                    .setAction(ScreenShareService.ACTION_DENY_VIEWER)
                    .putExtra(ScreenShareService.EXTRA_VIEWER_ID, viewerId))
                displayedViewerDialogs.remove(viewerId)
            }
            .setOnDismissListener { displayedViewerDialogs.remove(viewerId) }
            .setCancelable(false)
            .show()
    }

    private fun requestScreenPermission() {
        // Android requires its own consent for each new MediaProjection session.
        // Launch that single system prompt directly; avoid an extra in-app confirmation button.
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermission.launch(manager.createScreenCaptureIntent())
    }

    private fun showRequiredChoice() {
        AlertDialog.Builder(this)
            .setTitle("Screen-sharing permission required")
            .setMessage("QunView cannot share your screen unless you approve Android's permission.")
            .setCancelable(true)
            .setPositiveButton("Try again") { _, _ -> requestScreenPermission() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareViewerLink(link: String) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "View my QunView screen (with my permission): " + link)
        }
        startActivity(Intent.createChooser(share, "Share QunView link"))
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(serviceEvents)
            receiverRegistered = false
        }
        super.onDestroy()
    }
}
