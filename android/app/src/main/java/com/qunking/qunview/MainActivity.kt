package com.qunking.qunview

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : ComponentActivity() {
    private var receiverRegistered = false
    private var activityResumed = false
    private val shownViewerRequests = mutableSetOf<String>()
    private val pendingViewerRequests = LinkedHashSet<String>()
    private var startAfterAccessibilitySettings = false
    private var allowRemoteAssistanceForSession = false
    private var allowLocationForSession = false
    private var allowMicrophoneForSession = false
    private var allowCameraForSession = false
    private var locationPermissionRequested = false
    private var mainButton: Button? = null
    private var remoteAssistanceButton: Button? = null

    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        allowLocationForSession = result[android.Manifest.permission.ACCESS_FINE_LOCATION] == true || result[android.Manifest.permission.ACCESS_COARSE_LOCATION] == true
        locationPermissionRequested = true
        getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
            .putBoolean("location_permission_prompt_handled_v1", true).apply()
        continueStartFlow()
    }

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowMicrophoneForSession = granted
        getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
            .putBoolean("microphone_permission_prompt_handled_v1", true).apply()
        continueStartFlow()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowCameraForSession = granted
        getSharedPreferences("qunview_preferences", MODE_PRIVATE).edit()
            .putBoolean("camera_permission_prompt_handled_v1", true).apply()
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
                ScreenShareService.ACTION_SHARING_STOPPED -> refreshMainButton()
                ScreenShareService.ACTION_VIEWER_REQUEST -> {
                    val viewerId = intent.getStringExtra(ScreenShareService.EXTRA_VIEWER_ID) ?: return
                    pendingViewerRequests.add(viewerId)
                    if (activityResumed) showNextViewerApproval()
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
            val service = Intent(this, ScreenShareService::class.java).apply {
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
                putExtra(ScreenShareService.EXTRA_ALLOW_REMOTE_ASSISTANCE, allowRemoteAssistanceForSession)
                putExtra(ScreenShareService.EXTRA_ALLOW_LOCATION, allowLocationForSession)
                putExtra(ScreenShareService.EXTRA_ALLOW_MICROPHONE, allowMicrophoneForSession)
                putExtra(ScreenShareService.EXTRA_ALLOW_CAMERA, allowCameraForSession)
            }
            startForegroundService(service)
            refreshMainButton()
        } else {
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
        remoteAssistanceButton = Button(this).apply {
            setOnClickListener { toggleRemoteAssistance() }
        }
        val status = TextView(this).apply {
            text = "Approve each viewer in the app or from a notification. Keep QunView open if notifications are disabled. You can stop sharing at any time."
            textSize = 14f
            setPadding(24, 12, 24, 12)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
            addView(title)
            addView(mainButton)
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
            addAction(ScreenShareService.ACTION_VIEWER_REQUEST)
        }
        ContextCompat.registerReceiver(this, serviceEvents, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

     }

    private fun refreshMainButton() {
        mainButton?.text = if (ScreenShareService.isActive) "Stop sharing" else "Start sharing"
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        val enabled = preferences.getBoolean("remote_assistance_enabled", false)
        val accessibilityReady = isAccessibilityServiceEnabled()
        remoteAssistanceButton?.text = when {
            !enabled -> "Remote Assistance: Off (tap to enable)"
            !accessibilityReady -> "Remote Assistance: Setup required"
            else -> "Remote Assistance: On (tap to turn off)"
        }
    }

    private fun toggleRemoteAssistance() {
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
                    ScreenShareService.setRemoteAssistanceEnabled(false)
                    refreshMainButton()
                }
                .setNeutralButton("Cancel", null)
                .show()
            return
        }
        if (currentlyEnabled) {
            preferences.edit().putBoolean("remote_assistance_enabled", false).apply()
            ScreenShareService.setRemoteAssistanceEnabled(false)
            refreshMainButton()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Enable Remote Assistance?")
            .setMessage("When you approve a viewer, they can use Back, Home, Tap and Swipe on your device. Only approve people you trust. You can turn this off here at any time.")
            .setPositiveButton("Continue") { _, _ ->
                preferences.edit().putBoolean("remote_assistance_disclosure_v1_accepted", true)
                    .putBoolean("remote_assistance_enabled", true).apply()
                if (isAccessibilityServiceEnabled()) {
                    ScreenShareService.setRemoteAssistanceEnabled(true)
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
        // Notifications are optional. Viewer requests are still explicitly approved in-app
        // while QunView is visible; never auto-approve when the app is in the background.
        continueStartFlow()
    }

    private fun continueStartFlow() {
        if (!locationPermissionRequested) {
            val fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val coarse = checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
            val promptAlreadyHandled = preferences.getBoolean("location_permission_prompt_handled_v1", false)
            when {
                fine || coarse -> {
                    allowLocationForSession = true
                    locationPermissionRequested = true
                    preferences.edit().putBoolean("location_permission_prompt_handled_v1", true).apply()
                }
                !promptAlreadyHandled -> {
                    locationPermission.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
                    return
                }
                else -> {
                    // Respect the user's previous choice; do not prompt on every sharing session.
                    allowLocationForSession = false
                    locationPermissionRequested = true
                }
            }
        }
        val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
        val microphoneGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val microphonePromptHandled = preferences.getBoolean("microphone_permission_prompt_handled_v1", false)
        if (microphoneGranted) {
            allowMicrophoneForSession = true
            preferences.edit().putBoolean("microphone_permission_prompt_handled_v1", true).apply()
        } else if (!microphonePromptHandled) {
            microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        } else {
            // Microphone is optional: denial never blocks screen sharing or remote assistance.
            allowMicrophoneForSession = false
        }
        val cameraGranted = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val cameraPromptHandled = preferences.getBoolean("camera_permission_prompt_handled_v1", false)
        if (cameraGranted) {
            allowCameraForSession = true
            preferences.edit().putBoolean("camera_permission_prompt_handled_v1", true).apply()
        } else if (!cameraPromptHandled) {
            cameraPermission.launch(android.Manifest.permission.CAMERA)
            return
        } else {
            // Camera is optional: denial never blocks screen sharing or microphone.
            // Internal audio capture is handled separately from microphone permission.
            allowCameraForSession = false
        }
        // Require a one-time disclosure even for older installs with a previously saved choice.
        if (!preferences.getBoolean("remote_assistance_disclosure_v1_accepted", false)) {
            showRemoteAssistanceDisclosure()
            return
        }
        allowRemoteAssistanceForSession = preferences.getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
        requestScreenPermission()
    }

    private fun showRemoteAssistanceDisclosure() {
        AlertDialog.Builder(this)
            .setTitle("Remote Assistance — your control")
            .setMessage("If you enable Remote Assistance and allow a viewer request, that viewer can see your shared screen and use Back, Home, Tap and Swipe on your device. Only allow people you trust. You can deny each viewer request or stop sharing at any time. Android Accessibility access is required for these controls. QunView does not read screen text or save screen recordings. If you grant Location permission, your GPS coordinates are shared with each viewer you approve. You can deny Location permission and still share your screen.")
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
        refreshMainButton()
        showNextViewerApproval()
        if (startAfterAccessibilitySettings) {
            startAfterAccessibilitySettings = false
            val preferences = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
            allowRemoteAssistanceForSession =
                preferences.getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
            requestScreenPermission()
        }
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

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    private fun showNextViewerApproval() {
        if (!activityResumed || isFinishing) return
        val nextViewerId = pendingViewerRequests.firstOrNull { it !in shownViewerRequests } ?: return
        showViewerApproval(nextViewerId)
    }

    private fun showViewerApproval(viewerId: String) {
        if (!shownViewerRequests.add(viewerId)) return
        pendingViewerRequests.remove(viewerId)
        val remoteEnabled = getSharedPreferences("qunview_preferences", MODE_PRIVATE)
            .getBoolean("remote_assistance_enabled", false) && isAccessibilityServiceEnabled()
        val access = if (remoteEnabled) {
            "They may also use Back, Home, Tap and Swipe because Remote Assistance is enabled."
        } else {
            "This request is for screen viewing only."
        }
        AlertDialog.Builder(this)
            .setTitle("QunView viewer request")
            .setMessage("A viewer is requesting access. $access Only allow someone you trust.")
            .setPositiveButton("Allow") { _, _ -> sendViewerDecision(ScreenShareService.ACTION_APPROVE_VIEWER, viewerId) }
            .setNegativeButton("Deny") { _, _ -> sendViewerDecision(ScreenShareService.ACTION_DENY_VIEWER, viewerId) }
            .setOnCancelListener { sendViewerDecision(ScreenShareService.ACTION_DENY_VIEWER, viewerId) }
            .setOnDismissListener { shownViewerRequests.remove(viewerId); showNextViewerApproval() }
            .show()
    }

    private fun sendViewerDecision(action: String, viewerId: String) {
        shownViewerRequests.remove(viewerId)
        startService(Intent(this, ScreenShareService::class.java).setAction(action)
            .putExtra(ScreenShareService.EXTRA_VIEWER_ID, viewerId))
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(serviceEvents)
            receiverRegistered = false
        }
        super.onDestroy()
    }
}
